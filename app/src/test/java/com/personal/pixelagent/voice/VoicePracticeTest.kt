package com.personal.pixelagent.voice

import android.media.AudioDeviceInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class VoicePracticeTest {
    private val voice = ByteArray(4800) { 6 }
    private val quiet = ByteArray(4800)
    private fun VoiceSegmenter.record(bytes: ByteArray) = push(bytes, false, {}, { error("Unexpected timeout") })

    @Test fun practiceAndLiveKeepTheSameInteriorPauseButSkipExtraTrailingSilence() {
        val capture = VoiceSegmenter()
        repeat(10) { assertNull(capture.record(voice)) }
        repeat(10) { assertNull(capture.record(quiet)) }
        repeat(5) { assertNull(capture.record(voice)) }
        repeat(15) { assertNull(capture.record(quiet)) }
        val output = capture.record(quiet)
        val expected = ByteArray(32 * voice.size)
        expected.fill(6, 0, 10 * voice.size)
        expected.fill(6, 20 * voice.size, 25 * voice.size)
        assertArrayEquals(expected, output)
        assertFalse(capture.lastTruncated)
    }

    @Test fun quickReplyKeepsTheShortEndpointAfterDictation() {
        val capture = VoiceSegmenter()
        repeat(10) { assertNull(capture.record(voice)) }
        repeat(16) { capture.record(quiet) }
        repeat(3) { assertNull(capture.record(voice)) }
        repeat(6) { assertNull(capture.record(quiet)) }
        assertEquals(10 * voice.size, capture.record(quiet)?.size)
    }

    @Test fun replyDeadlineStopsOnSpeechOnsetEvenIfTheAnswerRunsPastIt() {
        val capture = VoiceSegmenter()
        var started = 0
        fun push(frame: ByteArray) = capture.push(frame, false, { started++ }, { error("Timed out while speaking") })
        repeat(148) { assertNull(push(quiet)) }
        repeat(2) { assertNull(push(voice)) }
        assertEquals(1, started)
        repeat(80) { assertNull(push(voice)) }
        repeat(12) { assertNull(push(quiet)) }
        repeat(15) { assertNull(push(voice)) }
        repeat(15) { assertNull(push(quiet)) }
        assertEquals(1, started)
        assertEquals((5 + 80 + 12 + 15 + 7) * voice.size, push(quiet)?.size)
    }

    @Test fun portableMicrophoneDescriptionAvoidsDeviceNamesAndSeparatesExternalInputs() {
        assertEquals("builtin", AudioDuplexController.microphoneRoute(AudioDeviceInfo.TYPE_BUILTIN_MIC, 12))
        assertEquals("external-7-13", AudioDuplexController.microphoneRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 13))
        assertEquals("external-7-14", AudioDuplexController.microphoneRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 14))
    }
}
