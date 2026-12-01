package com.personal.pixelagent

import com.personal.pixelagent.gatekeeper.messagingGroupStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessagingGroupStatusTest {
    @Test
    fun `modern chats can have a title regardless of participant count`() {
        assertEquals(false, messagingGroupStatus(reportedGroup = false, targetSdk = 34, hasConversationTitle = true))
        assertEquals(true, messagingGroupStatus(reportedGroup = true, targetSdk = 34, hasConversationTitle = false))
        assertNull(messagingGroupStatus(reportedGroup = null, targetSdk = 34, hasConversationTitle = false))
    }

    @Test
    fun `legacy messaging styles use conversation titles to identify groups`() {
        assertEquals(true, messagingGroupStatus(reportedGroup = false, targetSdk = 27, hasConversationTitle = true))
        assertEquals(false, messagingGroupStatus(reportedGroup = null, targetSdk = 27, hasConversationTitle = false))
        assertNull(messagingGroupStatus(reportedGroup = null, targetSdk = null, hasConversationTitle = false))
    }
}
