package com.personal.pixelagent.network

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.Executor
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only called with a locally resolved attachment on a matching, authorized message.
 * describe() uses bundled models and returns local text only. The separate jpeg() path
 * is reserved for an explicitly requested image and never forwards its original file.
 */
internal object LocalImageContext {
    private const val MAX_BYTES = 12 * 1024 * 1024
    private const val MAX_EDGE = 1440
    private const val MAX_JPEG = 450 * 1024
    private val mimeTypes = setOf("image/jpeg", "image/png", "image/webp", "image/gif",
        "image/heic", "image/heif", "image/avif", "image/bmp")
    private const val MIN_CONFIDENCE = 0.65f
    private const val EVIDENCE_LIMIT = 480
    private val workers = Dispatchers.IO.limitedParallelism(2)
    private val inlineExecutor = Executor { it.run() }
    private val labels by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(MIN_CONFIDENCE).build())
    }
    private val ocr by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    suspend fun describe(context: Context, uri: Uri): String {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return ""
        return withTimeoutOrNull(2800) {
            val bitmap = decode(context.contentResolver, uri) ?: return@withTimeoutOrNull ""
            withContext(workers) {
                val input = InputImage.fromBitmap(bitmap, 0)
                // Start both tasks before awaiting either. The tasks can outlive a
                // cancelled lookup, so never recycle their shared bitmap underneath them.
                val objects = start { labels.process(input) }
                val words = start { ocr.process(input) }
                val scores = objects?.completed()?.map { it.text to it.confidence }.orEmpty()
                evidence(scores, words?.completed()?.text.orEmpty())
            }
        }.orEmpty()
    }

    /** Caller selects a single matched MMS part or an active Google Messages grant.
     * No file or network URLs. The content provider rechecks read permission on open.
     */
    suspend fun jpeg(context: Context, uri: Uri): String {
        val authority = uri.authority ?: return ""
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || authority.isBlank() ||
            '@' in authority || uri.encodedAuthority != authority) return ""
        return withTimeoutOrNull(2800) {
            val source = decode(context.contentResolver, uri) ?: return@withTimeoutOrNull ""
            try {
                withContext(workers) { encode(source) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ""
            } finally {
                source.recycle()
            }
        }.orEmpty()
    }

    private suspend fun encode(source: Bitmap): String {
        var width = source.width
        var height = source.height
        val buffer = ByteArrayOutputStream()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        repeat(4) {
            currentCoroutineContext().ensureActive()
            // Render only the display pixels on a fresh white sRGB canvas. No EXIF,
            // GPS, embedded thumbnails, gain maps, file names or source bytes survive.
            val pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                Canvas(pixels).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(source, null, Rect(0, 0, width, height), paint)
                }
                for (quality in intArrayOf(88, 72)) {
                    currentCoroutineContext().ensureActive()
                    buffer.reset()
                    if (!pixels.compress(Bitmap.CompressFormat.JPEG, quality, buffer)) return ""
                    if (buffer.size() in 1..MAX_JPEG) return Base64.getEncoder().encodeToString(buffer.toByteArray())
                }
            } finally {
                pixels.recycle()
            }
            width = (width * 3 / 4).coerceAtLeast(1)
            height = (height * 3 / 4).coerceAtLeast(1)
        }
        return ""
    }

    private fun <T> start(block: () -> Task<T>): Task<T>? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun <T> Task<T>.completed(): T? = suspendCancellableCoroutine { reply ->
        addOnCompleteListener(inlineExecutor) { task ->
            if (reply.isActive) reply.resumeWith(Result.success(if (task.isSuccessful) task.result else null))
        }
    }

    // Cancel the remote provider call too. A slow or broken provider must not hold up the phone connection.
    private suspend fun decode(resolver: ContentResolver, uri: Uri): Bitmap? =
        suspendCancellableCoroutine { reply ->
            val signal = CancellationSignal()
            reply.invokeOnCancellation { signal.cancel() }
            workers.dispatch(reply.context) {
                if (!reply.isActive) return@dispatch
                val bitmap = try {
                    val bytes = resolver.openAssetFileDescriptor(uri, "r", signal)?.use { asset ->
                        if (asset.length > MAX_BYTES) return@use null
                        asset.createInputStream().use { it.readNBytes(MAX_BYTES + 1) }
                    }
                    if (bytes == null || bytes.isEmpty() || bytes.size > MAX_BYTES || !reply.isActive) null
                    else ImageDecoder.decodeBitmap(ImageDecoder.createSource(bytes)) { decoder, info, _ ->
                        // ImageDecoder handles EXIF orientation in the output bitmap.
                        val (w, h) = targetSize(info.size.width, info.size.height, info.mimeType)
                        decoder.setTargetSize(w, h)
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                    }
                } catch (_: Exception) {
                    null // Expired grants, missing data or unsupported formats reveal no details.
                }
                if (reply.isActive) reply.resumeWith(Result.success(bitmap))
            }
        }

    internal fun targetSize(width: Int, height: Int, mimeType: String): Pair<Int, Int> {
        require(mimeType in mimeTypes)
        require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= 100_000_000)
        val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height))
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    internal fun evidence(scores: List<Pair<String, Float>>, text: String): String {
        val tags = scores.filter { it.first.isNotBlank() && it.second in MIN_CONFIDENCE..1f }
            .sortedByDescending { it.second }.distinctBy { it.first.lowercase() }.take(5)
            .joinToString { (name, confidence) -> "$name (${(confidence * 100).roundToInt()}%)" }
        val visible = text.replace(Regex("[\\p{C}\\p{Z}\\s]+"), " ").trim()
        val result = listOfNotNull(
            tags.takeIf { it.isNotEmpty() }?.let { "Possible labels: $it." },
            visible.takeIf { it.isNotEmpty() }?.let { "Detected text: $it" },
        ).joinToString(" ")
        if (result.length <= EVIDENCE_LIMIT) return result
        val cut = if (result[EVIDENCE_LIMIT - 2].isHighSurrogate()) EVIDENCE_LIMIT - 2 else EVIDENCE_LIMIT - 1
        return result.take(cut) + "…"
    }
}
