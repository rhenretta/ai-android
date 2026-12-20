package com.personal.pixelagent.ui.components

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.personal.pixelagent.network.MobileIdentity
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer

/** The mobile client separately verifies the endpoint and pins the certificate before pairing. */
internal fun pairingHost(payload: String): String? = runCatching {
    val invitation = Json.decodeFromString<MobileIdentity>(payload.trim())
    require(invitation.code.isNotBlank() && invitation.token.isBlank() && invitation.interactive.isBlank())
    invitation.host
}.getOrNull()

internal fun decodeQr(source: LuminanceSource): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
} catch (_: ReaderException) {
    null // An ordinary preview frame with no complete QR symbol.
}

/** CameraX provides YUV_420_888. Its Y plane can have padding after each row. */
internal fun decodePreview(
    buffer: ByteBuffer, width: Int, height: Int, stride: Int
): String? {
    if (width <= 0 || height <= 0 || stride < width) return null
    val size = (height - 1L) * stride + width
    if (size > buffer.remaining()) return null
    val pixels = ByteArray(width * height)
    val start = buffer.position()
    for (y in 0 until height) {
        buffer.position(start + y * stride)
        buffer.get(pixels, y * width, width)
    }
    return decodeQr(PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false))
}
