package com.personal.pixelagent.network

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Simulate device-specific divideMessage results without accessing a modem. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalSmsSegmentsTest {
    private val label = "🤖 Joan · "

    private fun lossless(body: String, divide: (String) -> List<String>): List<String> {
        val parts = checkNotNull(smsSegments(body, divide))
        assertEquals(body, parts.joinToString(""))
        assertTrue(parts.size in 1..64)
        val limit = if (parts.size == 1) 70 else 67
        for (part in parts) {
            assertTrue(part.length in 1..limit)
            // Also catches an unpaired surrogate in the middle of a segment.
            assertTrue(Charsets.UTF_8.newEncoder().canEncode(part))
        }
        return parts
    }

    @Test fun validPlatformBoundariesArePreserved() {
        val expected = listOf(label + "a".repeat(40), "b".repeat(55))
        val body = expected.joinToString("")
        assertEquals(expected, lossless(body) { expected })
    }

    @Test fun platformExceptionStillAllowsOnePartAtSeventyUnitsAndTwoAtSeventyOne() {
        val one = label.padEnd(70, 'a')
        assertEquals(listOf(one), lossless(one) { throw IllegalStateException("divider unavailable") })
        val two = one + "b"
        assertEquals(2, lossless(two) { throw IllegalArgumentException("invalid encoding") }.size)
    }

    @Test fun preflightRobotSampleSurvivesEmptyLossyAndOversizedPlatformOutput() {
        val sample = "🤖".repeat(50)
        for (result in listOf(emptyList(), listOf("?".repeat(50)), listOf(sample),
            listOf(sample.take(60), "", sample.drop(60)))) {
            assertEquals(2, lossless(sample) { result }.size)
        }
    }

    @Test fun fallbackNeverDropsSpacesNormalizesAccentsOrSubstitutesScripts() {
        val body = label + "  café / cafe\u0301 — مرحبًا بالعالم\n你好世界, नमस्ते, 한글, 👩🏽‍💻, 🇺🇸  ".repeat(4)
        lossless(body) { it.replace("🤖", "?").replace("—", "-").trim().chunked(65) }
        lossless(body) { it.dropLast(1).chunked(65) }
        lossless(body) { it.chunked(65).reversed() }
    }

    @Test fun perfectlyRejoinedTextCanStillHaveAnInvalidSplitSurrogate() {
        // Position 67 cuts the rocket in half, even though joining both parts
        // would reproduce the original. Each part must stand alone.
        val body = label.padEnd(66, 'x') + "🚀" + "y".repeat(55)
        val parts = lossless(body) { it.chunked(67) }
        assertEquals(2, parts.size)
        assertTrue(parts.any { it.contains("🚀") })
    }

    @Test fun multipartLimitAppliesEvenToLosslessPlatformOutput() {
        val body = label.padEnd(135, 'z')
        assertEquals(3, lossless(body) { it.chunked(70) }.size)
    }

    @Test fun emptyOrMalformedOriginalIsNeverRepairedIntoADifferentMessage() {
        for (body in listOf("", label + "\uD800", "\uDC00" + label, label + "a\uD800b",
            label + "a\uDC00b", label + "\uDC00\uD800")) {
            assertNull(smsSegments(body, { listOf(it) }))
            assertNull(smsSegments(body, { emptyList() }))
        }
    }

    @Test fun limitAppliesToActualPartCountAfterMovingSurrogateBoundaries() {
        val maximum = label.padEnd(64 * 67, 'x')
        assertEquals(64, lossless(maximum) { emptyList() }.size)
        assertNull(smsSegments(maximum + "x", { it.chunked(67) }))
        // Each part can hold only 33 whole supplementary characters.
        val emoji = "🤖".repeat(64 * 33)
        assertEquals(64, lossless(emoji) { emptyList() }.size)
        assertNull(smsSegments(emoji + "🤖", { emptyList() }))
    }

    @Test fun carrierLookupFailureIsClassifiedWithoutSharingExceptionText() {
        for ((failure, reason) in listOf(SecurityException("PRIVATE getGroupIdLevel1") to "gid_denied",
            SecurityException("PRIVATE") to "denied", IllegalStateException("PRIVATE") to "error")) {
            val reports = mutableListOf<String>()
            val body = "🤖".repeat(50)
            val parts = smsSegments(body, { throw failure }) { reports.add(it) }
            assertEquals(listOf(reason), reports)
            assertEquals(listOf(66, 34), parts!!.map { it.length })
            assertEquals(body, parts.joinToString(""))
        }
    }

    @Test fun fallbackKeepsWholeGraphemesAndRejectsOneTooLargeToFit() {
        for (cluster in listOf("e\u0301", "🇺🇸", "👩🏽‍💻", "👨‍👩‍👧‍👦")) {
            val body = label.padEnd(66, 'a') + cluster + "b".repeat(20)
            assertTrue(lossless(body) { it.chunked(67) }[1].startsWith(cluster))
        }
        assertNull(smsSegments(label + "e" + "\u0301".repeat(70), { it.chunked(67) }))
    }
}
