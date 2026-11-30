package com.personal.pixelagent

import android.app.NotificationManager
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationSoundPolicyTest {
    @Test
    fun `new important alerts can sound when Do Not Disturb is off`() {
        assertEquals(
            NotificationChannelsManager.CHANNEL_URGENT,
            NotificationChannelsManager.selectUrgentChannel(true, NotificationManager.INTERRUPTION_FILTER_ALL)
        )
    }

    @Test
    fun `Do Not Disturb and unknown filter are silent even for important alerts`() {
        for (filter in listOf(
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_ALARMS,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        )) {
            assertEquals(
                NotificationChannelsManager.CHANNEL_URGENT_SILENT,
                NotificationChannelsManager.selectUrgentChannel(true, filter)
            )
        }
    }

    @Test
    fun `updates configured as silent remain quiet even outside Do Not Disturb`() {
        assertEquals(
            NotificationChannelsManager.CHANNEL_URGENT_SILENT,
            NotificationChannelsManager.selectUrgentChannel(false, NotificationManager.INTERRUPTION_FILTER_ALL)
        )
    }
}
