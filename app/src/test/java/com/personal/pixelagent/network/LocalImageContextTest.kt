package com.personal.pixelagent.network

import org.junit.Assert.*
import org.junit.Test

class LocalImageContextTest {
    @Test fun sizeBoundPreservesAspectRatioInEitherOrientationAndRejectsInvalidInput() {
        assertEquals(1440 to 1080, LocalImageContext.targetSize(4000, 3000, "image/jpeg"))
        assertEquals(1080 to 1440, LocalImageContext.targetSize(3000, 4000, "image/jpeg"))
        assertEquals(320 to 200, LocalImageContext.targetSize(320, 200, "image/jpeg"))
        assertEquals(1440 to 1, LocalImageContext.targetSize(9000, 1, "image/jpeg"))
        for (w in listOf(-1, 0, 20000, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { LocalImageContext.targetSize(w, 9000, "image/jpeg") }
        }
    }

    @Test fun decoderMustIdentifyAnAllowedRasterFormat() {
        for (mime in listOf("image/png", "image/jpeg", "image/heic", "image/webp", "image/avif")) {
            assertEquals(1440 to 720, LocalImageContext.targetSize(3000, 1500, mime))
        }
        for (mime in listOf("text/plain", "image/svg+xml", "application/octet-stream", "", "video/mp4")) {
            assertThrows(IllegalArgumentException::class.java) { LocalImageContext.targetSize(300, 100, mime) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalImageContext.targetSize(1_000_000, 1, "image/jpeg")
        }
    }

    @Test fun strongestLabelsOnlyWithNoFabricatedEvidence() {
        val labels = listOf("unknown" to 0.01f, "Pet" to 0.66f, "Dog" to 0.97f,
            "dog" to 0.71f, "Cat" to Float.NaN, "Foo" to 2f)
        assertEquals("Possible labels: Dog (97%), Pet (66%).", LocalImageContext.evidence(labels, ""))
        assertEquals("", LocalImageContext.evidence(listOf("object" to 0.5f), "  \r \t \n"))
    }

    @Test fun detectedTextSurvivesAnUncertainSceneAndControlCharactersAreRemoved() {
        val text = " DINNER AT SEVEN \n\t TABLE\u202EFOR TWO\u0000"
        assertEquals("Detected text: DINNER AT SEVEN TABLE FOR TWO",
            LocalImageContext.evidence(emptyList(), text))
    }

    @Test fun evidenceLengthIsBoundedWithoutSplittingUnicodePairs() {
        val text = LocalImageContext.evidence(listOf("Poster" to 0.95f), "🎶".repeat(500))
        assertTrue(text.startsWith("Possible labels: Poster (95%). Detected text: 🎶"))
        assertTrue(text.endsWith("🎶…"))
        assertTrue(text.length in 479..480)
    }
}
