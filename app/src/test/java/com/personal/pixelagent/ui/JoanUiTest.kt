package com.personal.pixelagent.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.gatekeeper.CapturedNotificationPayload
import com.personal.pixelagent.gatekeeper.ScreeningPolicy
import com.personal.pixelagent.ui.components.decodePreview
import com.personal.pixelagent.ui.components.notificationRule
import com.personal.pixelagent.ui.components.pairingHost
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JoanUiTest {
    private val invite = """{"host":"joan.ciclops.io","port":443,"pin":"${"a".repeat(64)}","code":"fixture"}"""

    @Test
    fun scannerReadsRotatedPreviewWithPaddedRows() {
        val width = 320
        val stride = 336
        val qr = QRCodeWriter().encode(invite, BarcodeFormat.QR_CODE, width, width)
        val plane = ByteBuffer.allocateDirect(stride * width + 3)
        plane.position(3)
        for (y in 0 until width) {
            for (x in 0 until width) {
                plane.put(3 + y * stride + x, if (qr[y, width - x - 1]) 0.toByte() else 255.toByte())
            }
        }
        val scanned = decodePreview(plane, width, width, stride)
        assertEquals(invite, scanned)
        assertEquals("joan.ciclops.io", pairingHost(requireNotNull(scanned)))
    }

    @Test
    fun malformedOrUnrelatedCodesDoNotOpenConfirmation() {
        assertNull(decodePreview(ByteBuffer.allocate(32), 16, 16, 16))
        assertNull(decodePreview(ByteBuffer.allocate(1024), 32, 32, 32))
        assertNull(pairingHost("https://example.org/"))
        assertNull(pairingHost(invite.replace("joan.ciclops.io", "another.example")))
        assertNull(pairingHost(invite.replace("443", "8443")))
        assertNull(pairingHost("""{"host":"joan.ciclops.io"}"""))
        assertNull(pairingHost("""{"host":"joan.ciclops.io","pin":"x","code":""}"""))
    }

    @Test
    fun ruleFromNotificationMatchesOnlyTheOriginalSenderAndAppWhileOffline() {
        val record = NotificationRecordEntity(sbnKey = "n1", packageName = "test.chat", appName = "Chat",
            sender = "Maya", title = "Group", body = "Your flight", tier = TriageTier.URGENT, reasoningRationale = "Direct text")
        val item = CapturedNotificationPayload(record.sbnKey, null, record.packageName, record.appName,
            "msg", true, record.sender, record.title, record.body, emptyList(), record.postedAt, true)
        for ((action, tier) in mapOf("Alert" to TriageTier.URGENT, "Hold" to TriageTier.SUMMARY, "Block" to TriageTier.SPAM)) {
            val rule = MemoryEntity(category = MemoryCategory.PREFERENCE, content = notificationRule(record, action),
                sourceSummary = "Rule from details")
            assertEquals(tier, ScreeningPolicy.fallback(item, listOf(rule)).tier)
            assertEquals(TriageTier.PASSTHROUGH_ERROR, ScreeningPolicy.fallback(item.copy(sender = "New"), listOf(rule)).tier)
            assertEquals(TriageTier.PASSTHROUGH_ERROR,
                ScreeningPolicy.fallback(item.copy(packageName = "other", appName = "Other"), listOf(rule)).tier)
        }
    }
}
