package com.personal.pixelagent.network

import android.content.pm.PackageManager
import com.personal.pixelagent.BuildConfig
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Ordinary phone work can run concurrently. Installation is exclusive and
 * acquires admission only after the phone and the hub both check for active work. */
internal class DeviceIdleGate {
    @Volatile var installing = false
        private set
    private var active = 0

    @Synchronized fun enter(): Boolean {
        if (installing) return false
        active++
        return true
    }

    @Synchronized fun leave() { check(active > 0); active-- }

    @Synchronized fun whenIdle(block: () -> Unit) {
        if (!installing && active == 0) block()
    }

    @Synchronized fun pause(idle: () -> Boolean): Boolean {
        if (installing || active != 0 || !idle()) return false
        installing = true
        return true
    }

    @Synchronized fun holdForRecovery() { installing = true }

    @Synchronized fun resume() { installing = false }
}

@Serializable
internal data class AndroidRelease(
    val platform: String, val version_code: Int, val version_name: String, val size: Long, val sha256: String
) {
    fun verifyBytes(apk: File) {
        require(apk.isFile && apk.length() == size)
        val hash = MessageDigest.getInstance("SHA-256")
        apk.inputStream().buffered().use {
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = it.read(buffer)
                if (count == -1) break
                hash.update(buffer, 0, count)
            }
        }
        require(hash.digest().joinToString("") { "%02x".format(it) } == sha256)
    }

    fun verifyPackage(apk: File, packages: PackageManager) {
        verifyBytes(apk)
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val installed = packages.getPackageInfo(BuildConfig.APPLICATION_ID, flags)
        val candidate = checkNotNull(packages.getPackageArchiveInfo(apk.absolutePath, flags))
        require(candidate.packageName == installed.packageName && candidate.packageName == BuildConfig.APPLICATION_ID &&
            candidate.longVersionCode == version_code.toLong() && candidate.longVersionCode > installed.longVersionCode &&
            candidate.versionName == version_name)
        val currentKeys = checkNotNull(installed.signingInfo).apkContentsSigners.toSet()
        val newKeys = checkNotNull(candidate.signingInfo).apkContentsSigners.toSet()
        require(currentKeys.isNotEmpty() && currentKeys == newKeys)
    }

    companion object {
        fun read(frame: JsonObject, trustedPublicKey: ByteArray): AndroidRelease {
            val data = Base64.getDecoder().decode(frame.string("signed"))
            val signature = Base64.getDecoder().decode(frame.string("signature"))
            require(data.size in 1..2048 && signature.size in 1..128)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(trustedPublicKey))
            // The envelope's public_key is untrusted. Use the key shipped in this app.
            val valid = Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(data)
                verify(signature)
            }
            require(valid)
            val release = Json.decodeFromString<AndroidRelease>(data.decodeToString(throwOnInvalidSequence = true))
            require(release.platform == "android" && release.size in 1..(512L shl 20) &&
                release.version_code > 0 && release.version_name.matches(Regex("[A-Za-z0-9._+-]{1,64}")) &&
                release.sha256.matches(Regex("[0-9a-f]{64}")))
            return release
        }
    }
}

// Match joan_os/device_updates.py. Keep the shared socket available for interactive work.
private const val CHUNK_BYTES = 384 * 1024
private const val DOWNLOAD_WINDOW = 3

internal suspend fun downloadRelease(
    release: AndroidRelease, file: File, onProgress: (Int) -> Unit = {}, get: suspend (Long) -> JsonObject
) = coroutineScope {
    var written = file.length()
    require(written <= release.size)
    var percent = (100L * written / release.size).toInt()
    onProgress(percent)
    if (written == release.size) return@coroutineScope

    fun request(offset: Long) = async {
        val reply = get(offset)
        require(reply.string("status") == "ok" && reply["offset"] == JsonPrimitive(offset))
        val data = reply.string("data")
        require(data.length <= CHUNK_BYTES / 3 * 4)
        Base64.getDecoder().decode(data).also { require(it.size in 1..CHUNK_BYTES) }
    }

    // Requests may finish out of order. Only the writer advances the resume point,
    // and even completed replies count against the window until written.
    val pending = ArrayDeque<Deferred<ByteArray>>()
    var next = written
    file.outputStreamForResume().use { target ->
        while (written < release.size) {
            while (pending.size < DOWNLOAD_WINDOW && next < release.size) {
                pending.addLast(request(next))
                next += CHUNK_BYTES
            }
            val end = minOf(written + CHUNK_BYTES, release.size)
            var chunk = pending.removeFirst()
            while (true) {
                val bytes = chunk.await()
                ensureActive()
                require(written + bytes.size <= end)
                target.write(bytes)
                written += bytes.size
                val progress = (100L * written / release.size).toInt()
                if (progress != percent) {
                    percent = progress
                    onProgress(progress)
                }
                if (written == end) break
                // A short read leaves a gap before the next queued offset.
                chunk = request(written)
            }
        }
        target.fd.sync()
    }
}

private fun File.outputStreamForResume() = java.io.FileOutputStream(this, true)
