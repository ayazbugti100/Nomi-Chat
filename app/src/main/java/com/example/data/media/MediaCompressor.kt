package com.example.data.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Shared media compression & resizing pipeline for Neon Chat.
 * Shrinks and re-encodes large gallery photos into compact JPEG data URIs on IO threads
 * so chat images, avatars, banners, and stories send and sync quickly over WebSocket.
 */
object MediaCompressor {
    private const val TAG = "MediaCompressor"

    const val AVATAR_MAX_DIM = 256
    const val AVATAR_MIN_DIM = 96
    const val AVATAR_MAX_CHARS = 55_000

    const val BANNER_MAX_DIM = 640
    const val BANNER_MIN_DIM = 160
    const val BANNER_MAX_CHARS = 75_000

    const val CHAT_IMAGE_MAX_DIM = 840
    const val CHAT_IMAGE_MIN_DIM = 180
    const val CHAT_IMAGE_MAX_CHARS = 95_000

    const val STORY_IMAGE_MAX_DIM = 960
    const val STORY_IMAGE_MIN_DIM = 200
    const val STORY_IMAGE_MAX_CHARS = 125_000

    private const val MAX_STORY_VIDEO_RAW_BYTES = 520_000
    private const val MAX_STORY_VIDEO_TRIM_BYTES = 480_000L
    private const val MAX_STORY_VIDEO_DATA_CHARS = 750_000

    fun encodeAvatarDataUri(context: Context, uri: Uri): String? {
        val decoded = decodeSampledBitmap(context, uri, AVATAR_MAX_DIM) ?: return null
        return try {
            compressBitmapUnderLimit(decoded, AVATAR_MAX_DIM, AVATAR_MIN_DIM, AVATAR_MAX_CHARS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compress avatar image", e)
            null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun encodeBannerDataUri(context: Context, uri: Uri): String? {
        val decoded = decodeSampledBitmap(context, uri, BANNER_MAX_DIM) ?: return null
        return try {
            compressBitmapUnderLimit(decoded, BANNER_MAX_DIM, BANNER_MIN_DIM, BANNER_MAX_CHARS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compress banner image", e)
            null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun encodeChatImageDataUri(context: Context, uri: Uri): String? {
        val decoded = decodeSampledBitmap(context, uri, CHAT_IMAGE_MAX_DIM) ?: return null
        return try {
            compressBitmapUnderLimit(decoded, CHAT_IMAGE_MAX_DIM, CHAT_IMAGE_MIN_DIM, CHAT_IMAGE_MAX_CHARS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compress chat gallery photo", e)
            null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun encodeBitmapToChatDataUri(original: Bitmap): String? {
        return compressBitmapUnderLimit(original, CHAT_IMAGE_MAX_DIM, CHAT_IMAGE_MIN_DIM, CHAT_IMAGE_MAX_CHARS)
    }

    fun encodeStoryImageDataUri(context: Context, uri: Uri): String? {
        val decoded = decodeSampledBitmap(context, uri, STORY_IMAGE_MAX_DIM) ?: return null
        return try {
            compressBitmapUnderLimit(decoded, STORY_IMAGE_MAX_DIM, STORY_IMAGE_MIN_DIM, STORY_IMAGE_MAX_CHARS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compress story photo", e)
            null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun encodeVideoStoryDataUri(context: Context, uri: Uri): Pair<String?, String> {
        val directBytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16_384)
                var total = 0
                while (true) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_STORY_VIDEO_RAW_BYTES) return@use null
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
        }.getOrNull()
        if (directBytes != null && directBytes.isNotEmpty()) {
            val encoded = "data:video/mp4;base64," + Base64.encodeToString(directBytes, Base64.NO_WRAP)
            if (encoded.length <= MAX_STORY_VIDEO_DATA_CHARS) {
                return encoded to "video"
            }
        }

        val trimmedFile = File(context.cacheDir, "story_trim_${System.currentTimeMillis()}.mp4")
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(context, uri, null)
            muxer = MediaMuxer(trimmedFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = mutableMapOf<Int, Int>()
            var hasVideoTrack = false
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val dstIdx = muxer.addTrack(format)
                    trackMap[i] = dstIdx
                    extractor.selectTrack(i)
                    if (mime.startsWith("video/")) hasVideoTrack = true
                }
            }
            if (hasVideoTrack && trackMap.isNotEmpty()) {
                muxer.start()
                muxerStarted = true
                val byteBuffer = ByteBuffer.allocate(256 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()
                var accumulatedBytes = 0L
                while (true) {
                    val sampleTrack = extractor.sampleTrackIndex
                    if (sampleTrack < 0) break
                    val sampleSize = extractor.readSampleData(byteBuffer, 0)
                    if (sampleSize < 0) break
                    if (accumulatedBytes + sampleSize > MAX_STORY_VIDEO_TRIM_BYTES) break
                    val dstIdx = trackMap[sampleTrack]
                    if (dstIdx != null) {
                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        bufferInfo.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                        bufferInfo.flags = extractor.sampleFlags
                        muxer.writeSampleData(dstIdx, byteBuffer, bufferInfo)
                        accumulatedBytes += sampleSize
                    }
                    extractor.advance()
                }
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                    muxerStarted = false
                }
                val bytes = trimmedFile.takeIf { it.exists() && it.length() in 1..MAX_STORY_VIDEO_RAW_BYTES }
                    ?.readBytes()
                if (bytes != null && bytes.isNotEmpty()) {
                    val encoded = "data:video/mp4;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                    if (encoded.length <= MAX_STORY_VIDEO_DATA_CHARS) {
                        return encoded to "video"
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Video remux trim fallback to frame", e)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
            runCatching { trimmedFile.delete() }
        }

        val posterBitmap = runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull()
        return if (posterBitmap != null) {
            val encoded = compressBitmapUnderLimit(posterBitmap, STORY_IMAGE_MAX_DIM, STORY_IMAGE_MIN_DIM, STORY_IMAGE_MAX_CHARS)
            if (!posterBitmap.isRecycled) posterBitmap.recycle()
            encoded to "image"
        } else {
            null to "image"
        }
    }

    fun resolveDisplayFileName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        }.getOrNull()
        return queried?.trim()?.takeIf { it.isNotBlank() }?.take(80)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.take(80)
            ?: "Document"
    }

    fun computeScaledDimensions(srcWidth: Int, srcHeight: Int, maxDim: Int): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0) return 1 to 1
        val longest = max(srcWidth, srcHeight)
        if (longest <= maxDim) return srcWidth to srcHeight
        val scale = maxDim.toFloat() / longest.toFloat()
        return (srcWidth * scale).toInt().coerceAtLeast(1) to (srcHeight * scale).toInt().coerceAtLeast(1)
    }

    fun compressBitmapUnderLimit(
        original: Bitmap,
        initialMaxDim: Int,
        minMaxDim: Int,
        maxChars: Int
    ): String? {
        return try {
            var maxDim = initialMaxDim
            var bestCandidate: String? = null
            val baos = ByteArrayOutputStream(24_576)
            while (maxDim >= minMaxDim) {
                val (targetW, targetH) = computeScaledDimensions(original.width, original.height, maxDim)
                val scaled = if (targetW == original.width && targetH == original.height) {
                    original
                } else {
                    Bitmap.createScaledBitmap(original, targetW, targetH, true)
                }
                val jpegReady = ensureOpaqueBitmapForJpeg(scaled)
                var quality = 76
                while (quality >= 24) {
                    baos.reset()
                    jpegReady.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                    val candidate = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    bestCandidate = candidate
                    if (candidate.length <= maxChars) {
                        if (jpegReady !== scaled && !jpegReady.isRecycled) jpegReady.recycle()
                        if (scaled !== original && !scaled.isRecycled) scaled.recycle()
                        return candidate
                    }
                    quality -= 14
                }
                if (jpegReady !== scaled && !jpegReady.isRecycled) jpegReady.recycle()
                if (scaled !== original && !scaled.isRecycled) scaled.recycle()
                maxDim = (maxDim * 2) / 3
            }
            bestCandidate?.takeIf { it.length <= maxChars + 20_000 }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compress bitmap media", e)
            null
        }
    }

    private fun ensureOpaqueBitmapForJpeg(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val flattened = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(flattened)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, 0f, 0f, null)
        return flattened
    }

    private fun decodeSampledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decodedFast = runCatching {
                val source = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val (targetW, targetH) = computeScaledDimensions(info.size.width, info.size.height, maxDim)
                    if (targetW < info.size.width || targetH < info.size.height) {
                        decoder.setTargetSize(targetW, targetH)
                    }
                }
            }.getOrNull()
            if (decodedFast != null) return decodedFast
        }
        return decodeLegacySampledBitmap(context, uri, maxDim)
    }

    private fun decodeLegacySampledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var inSampleSize = 1
        while ((srcW / (inSampleSize * 2)) >= maxDim || (srcH / (inSampleSize * 2)) >= maxDim) {
            inSampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val rotationDegrees = runCatching {
            context.contentResolver.openInputStream(uri)?.use { exifStream ->
                when (
                    ExifInterface(exifStream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                ) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        }.getOrDefault(0f)

        return if (rotationDegrees != 0f) {
            val matrix = Matrix().apply { postRotate(rotationDegrees) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } else {
            decoded
        }
    }
}
