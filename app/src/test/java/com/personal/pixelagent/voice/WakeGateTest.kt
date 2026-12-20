package com.personal.pixelagent.voice

import org.junit.Assert.*
import org.junit.Test

class WakeGateTest {
    @Test fun candidatesRequireTwoConsecutiveScoresAndAnExactLocalPhrase() {
        val gate = WakeGate()
        repeat(25) { assertFalse(gate.accept(1f)) }
        assertFalse(gate.confirm("hey joan"))
        assertFalse(gate.accept(0.25f))
        assertFalse(gate.accept(0.249f))
        assertFalse(gate.accept(0.25f))
        assertTrue(gate.accept(0.25f))
        assertTrue(gate.confirm("hey joan"))
        for (alternative in listOf("john", "joe", "jane", "joy", "june", "jones", "[unk]", "joan [unk]")) {
            assertFalse(gate.confirm("hey $alternative"))
        }
        gate.reset()
        assertFalse(gate.confirm("hey joan"))
    }

    @Test fun candidateContainsJustLastTwoSecondsInOrderThenThreeHundredMsOfSilence() {
        val phrase = WakePhraseBuffer()
        val sequence = ShortArray(37_111) { (it + 1).toShort() }
        for (chunk in sequence.asList().chunked(1_280)) phrase.append(chunk.toShortArray())
        assertArrayEquals(sequence.copyOfRange(sequence.size - 32_000, sequence.size) + ShortArray(4_800),
            phrase.withTrailingSilence())
        phrase.reset()
        assertArrayEquals(ShortArray(36_800), phrase.withTrailingSilence())
    }

    @Test fun warmupAndIsolatedPeaksCannotWakeThePhone() {
        val gate = WakeGate()
        repeat(2) {
            repeat(25) { assertFalse(gate.accept(1f)) }
            assertFalse(gate.accept(0.9f))
            assertFalse(gate.accept(0.15f))
            assertFalse(gate.accept(0.9f))
            assertTrue(gate.accept(0.8f))
            assertFalse(gate.accept(0.9f))
            gate.reset()
        }
    }
}
