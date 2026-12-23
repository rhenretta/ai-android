package com.personal.pixelagent.network

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

class AndroidReleaseTest {
    @get:Rule val temporary = TemporaryFolder()
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val bytes = "small test package".toByteArray()
    private val release = AndroidRelease("android", 123, "2.8.0", bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })

    private fun encoded(data: ByteArray) = Base64.getEncoder().encodeToString(data)
    private val block = 384 * 1024L
    private fun chunk(offset: Long, data: ByteArray) = siteStatus("ok") {
        put("offset", offset)
        put("data", encoded(data.copyOfRange(offset.toInt(), minOf(offset + block, data.size.toLong()).toInt())))
    }
    private fun sign(manifest: AndroidRelease): JsonObject {
        val data = Json.encodeToString(manifest).toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private); update(data); sign()
        }
        return buildJsonObject {
            put("signed", encoded(data)); put("signature", encoded(signature)); put("public_key", encoded(keys.public.encoded))
        }
    }

    @Test fun onlyPinnedSignaturesForAndroidCanAuthorizeDownloads() {
        val frame = sign(release)
        val wrongKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().public
        assertEquals(release, AndroidRelease.read(frame, keys.public.encoded))
        assertTrue(runCatching { AndroidRelease.read(frame, wrongKey.encoded) }.isFailure)
        for (invalid in listOf(release.copy(platform = "mac"), release.copy(version_code = 0),
            release.copy(sha256 = "invalid"), release.copy(size = Long.MAX_VALUE), release.copy(version_name = "bad/../name"))) {
            assertTrue(runCatching { AndroidRelease.read(sign(invalid), keys.public.encoded) }.isFailure)
        }
        val edited = JsonObject(frame + ("signed" to JsonPrimitive(encoded(bytes))))
        assertTrue(runCatching { AndroidRelease.read(edited, keys.public.encoded) }.isFailure)
    }

    @Test fun interruptedTransferResumesAtExactOffsetAndVerifiesFinalArtifact() = runBlocking {
        val file = temporary.newFile()
        file.writeBytes(bytes.take(4).toByteArray())
        val offsets = mutableListOf<Long>()
        downloadRelease(release, file) { offset ->
            offsets += offset
            siteStatus("ok") {
                put("offset", offset)
                put("data", encoded(bytes.drop(offset.toInt()).take(5).toByteArray()))
            }
        }
        assertEquals(listOf(4L, 9L, 14L), offsets)
        release.verifyBytes(file)
        file.writeBytes(bytes.reversedArray())
        assertThrows(IllegalArgumentException::class.java) { release.verifyBytes(file) }
        file.writeBytes(byteArrayOf())
        val invalid = runCatching {
            downloadRelease(release, file) { offset ->
                siteStatus("ok") { put("offset", offset + 1); put("data", encoded(bytes)) }
            }
        }
        assertTrue(invalid.isFailure)
        assertEquals(0L, file.length())
    }

    @Test fun threeReadsCanStartTogetherButOnlyContiguousWritesAdvanceProgress() = runTest {
        val data = ByteArray((4 * block + block / 2).toInt()) { (it / block).toByte() }
        val file = temporary.newFile()
        val started = mutableListOf<Long>()
        val progress = mutableListOf<Int>()
        val releaseFirst = CompletableDeferred<Unit>()
        val download = launch {
            downloadRelease(release.copy(size = data.size.toLong()), file, onProgress = {
                assertEquals(100L * file.length() / data.size, it.toLong())
                progress += it
            }) { offset ->
                started += offset
                if (offset == 0L) releaseFirst.await()
                chunk(offset, data)
            }
        }
        testScheduler.runCurrent()
        assertEquals(listOf(0L, block, 2 * block), started.sorted())
        assertEquals(listOf(0), progress)
        assertEquals(0L, file.length())
        releaseFirst.complete(Unit)
        download.join()
        assertEquals((0L..4L).map { it * block }, started.sorted())
        assertEquals(listOf(0, 22, 44, 66, 88, 100), progress)
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun invalidLaterReplyCancelsOutstandingReadsWithoutRetryingOrWritingAcrossGap() = runTest {
        val file = temporary.newFile()
        file.writeBytes(bytes)
        val start = file.length()
        val calls = mutableListOf<Long>()
        var stopped = false
        val failure = runCatching {
            downloadRelease(release.copy(size = start + 2 * block), file) { offset ->
                calls += offset
                if (offset == start) {
                    try { awaitCancellation() } finally { stopped = true }
                }
                siteStatus("ok") { put("offset", start); put("data", encoded(bytes)) }
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(stopped)
        assertEquals(listOf(start, start + block), calls)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun cancellationResumesFromLastWriteAndACompleteFileNeedsNoRequests() = runTest {
        val data = ByteArray((2 * block + 15).toInt()) { (it % 251).toByte() }
        val manifest = release.copy(size = data.size.toLong(),
            sha256 = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })
        val file = temporary.newFile()
        val download = launch {
            downloadRelease(manifest, file) { offset ->
                if (offset == block) awaitCancellation()
                chunk(offset, data)
            }
        }
        testScheduler.runCurrent()
        download.cancelAndJoin()
        assertEquals(block, file.length())
        val offsets = mutableListOf<Long>()
        val progress = mutableListOf<Int>()
        downloadRelease(manifest, file, onProgress = { progress += it }) { offset ->
            offsets += offset
            chunk(offset, data)
        }
        assertEquals(listOf(block, 2 * block), offsets.sorted())
        assertEquals(listOf(49, 99, 100), progress)
        progress.clear()
        downloadRelease(manifest, file, onProgress = { progress += it }) { error("Already staged") }
        assertEquals(listOf(100), progress)
        manifest.verifyBytes(file)
    }

    @Test fun interruptionRecoveryChecksTheActualVersionAndNeverAssumesCommitSucceeded() {
        val pending = InstallTicket(5, "nonce", 22, "2.7.1", "committed")
        assertEquals("ready", pending.recoveredState(22, "2.7.1"))
        assertEquals("failed", pending.recoveredState(22, "unexpected"))
        assertEquals("failed", pending.recoveredState(21, "2.7.0"))
        assertEquals("failed", pending.copy(state = "preparing").recoveredState(21, "2.7.0"))
        assertEquals("waiting", pending.recoveredState(21, "2.7.0", true))
        assertEquals("waiting", pending.recoveredState(22, "2.7.1", true))
        assertEquals("waiting", pending.copy(state = "prompt").recoveredState(21, "2.7.0", true))
        assertEquals("failed", pending.copy(state = "prompt").recoveredState(21, "2.7.0", false))
        assertEquals("needs_approval", pending.copy(state = "approval").recoveredState(21, "2.7.0", true))
        assertEquals("ready", pending.recoveredState(23, "2.7.2"))
    }

    @Test fun idleGateAllowsConcurrentWorkAndBlocksNewWorkOnlyDuringInstallation() {
        val gate = DeviceIdleGate()
        assertTrue(gate.enter())
        assertTrue(gate.enter())
        assertFalse(gate.pause { true })
        gate.leave()
        assertFalse(gate.pause { true })
        gate.leave()
        assertFalse(gate.pause { false })
        assertTrue(gate.pause { true })
        assertFalse(gate.enter())
        assertFalse(gate.pause { true })
        gate.resume()
        assertTrue(gate.enter())
        gate.leave()
    }
}
