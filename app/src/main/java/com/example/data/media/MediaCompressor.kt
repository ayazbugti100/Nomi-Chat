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
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.provider.OpenableColumns
import android.graphics.SurfaceTexture
import android.util.Base64
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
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
    const val STORY_IMAGE_MIN_DIM = 128
    const val STORY_IMAGE_MAX_CHARS = 160_000

    private const val MAX_STORY_VIDEO_RAW_BYTES = 650_000
    private const val MAX_STORY_VIDEO_TRIM_BYTES = 560_000L
    private const val MAX_STORY_VIDEO_DATA_CHARS = 950_000

    private const val MAX_STORY_AUDIO_RAW_BYTES = 650_000
    private const val MAX_STORY_AUDIO_TRIM_BYTES = 560_000L
    private const val MAX_STORY_AUDIO_DATA_CHARS = 950_000

    enum class StoryMediaKind {
        IMAGE,
        VIDEO,
        AUDIO
    }

    fun detectStoryMediaKind(context: Context, uri: Uri): StoryMediaKind {
        val mime = runCatching { context.contentResolver.getType(uri).orEmpty().lowercase() }.getOrDefault("")
        when {
            mime.startsWith("video/") -> return StoryMediaKind.VIDEO
            mime.startsWith("audio/") -> return StoryMediaKind.AUDIO
            mime.startsWith("image/") -> return StoryMediaKind.IMAGE
        }
        val name = resolveDisplayFileName(context, uri).lowercase()
        val uriTail = uri.toString().substringBefore('?').substringAfterLast('/').lowercase()
        val ext = name.substringAfterLast('.', uriTail.substringAfterLast('.', ""))
        if (ext in setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "amr", "3ga", "mid", "midi")) {
            return StoryMediaKind.AUDIO
        }
        if (ext in setOf("mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")) {
            return StoryMediaKind.VIDEO
        }
        val probe = runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                when {
                    hasVideo.equals("yes", ignoreCase = true) -> StoryMediaKind.VIDEO
                    hasAudio.equals("yes", ignoreCase = true) -> StoryMediaKind.AUDIO
                    else -> null
                }
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull()
        return probe ?: StoryMediaKind.IMAGE
    }

    fun extractAudioMetadataLabel(context: Context, uri: Uri): String {
        val meta = runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty().trim()
                val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty().trim()
                when {
                    title.isNotBlank() && artist.isNotBlank() -> "$title • $artist"
                    title.isNotBlank() -> title
                    else -> ""
                }
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrDefault("")
        if (meta.isNotBlank()) return meta.take(60)
        val fileName = resolveDisplayFileName(context, uri)
            .substringBeforeLast('.')
            .replace('_', ' ')
            .trim()
        return fileName.ifBlank { "Audio Track" }.take(60)
    }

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
        val rawMime = runCatching { context.contentResolver.getType(uri).orEmpty().lowercase() }
            .getOrDefault("")
            .takeIf { it.startsWith("video/") }
            ?: "video/mp4"
        // Allow slightly larger raw bytes since MAX_STORY_VIDEO_DATA_CHARS = 950_000 (~712 KB raw binary)
        val directBytes = readBytesBounded(context, uri, 685_000)
        if (directBytes != null && directBytes.isNotEmpty()) {
            val encoded = "data:$rawMime;base64," + Base64.encodeToString(directBytes, Base64.NO_WRAP)
            if (encoded.length <= MAX_STORY_VIDEO_DATA_CHARS) {
                return encoded to "video"
            }
        }

        // Attempt full-duration adaptive H.264 re-encode so the entire video uploads cleanly within budget
        val transcodedBytes = transcodeFullVideoToBudget(
            context = context,
            uri = uri,
            targetRawBytes = 640_000L,
            maxRawBytes = 695_000L
        )
        if (transcodedBytes != null && transcodedBytes.isNotEmpty()) {
            val encoded = "data:video/mp4;base64," + Base64.encodeToString(transcodedBytes, Base64.NO_WRAP)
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
                if (mime.startsWith("video/")) {
                    runCatching {
                        val dstIdx = muxer.addTrack(format)
                        trackMap[i] = dstIdx
                        extractor.selectTrack(i)
                        hasVideoTrack = true
                    }.onFailure { err ->
                        Log.w(TAG, "Skipping unsupported video track $mime", err)
                    }
                }
            }
            if (hasVideoTrack) {
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        runCatching {
                            val dstIdx = muxer.addTrack(format)
                            trackMap[i] = dstIdx
                            extractor.selectTrack(i)
                        }.onFailure { err ->
                            Log.w(TAG, "Skipping incompatible audio track $mime during video trim", err)
                        }
                    }
                }
            }
            if (hasVideoTrack && trackMap.isNotEmpty()) {
                muxer.start()
                muxerStarted = true
                val byteBuffer = ByteBuffer.allocate(256 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()
                var accumulatedBytes = 0L
                val trimLimit = 665_000L
                while (true) {
                    val sampleTrack = extractor.sampleTrackIndex
                    if (sampleTrack < 0) break
                    val sampleSize = extractor.readSampleData(byteBuffer, 0)
                    if (sampleSize < 0) break
                    if (accumulatedBytes + sampleSize > trimLimit) break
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
                val bytes = trimmedFile.takeIf { it.exists() && it.length() in 1..695_000L }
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
                    ?: retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(-1L)
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrNull()
        return if (posterBitmap != null) {
            val encoded = compressBitmapUnderLimit(posterBitmap, STORY_IMAGE_MAX_DIM, STORY_IMAGE_MIN_DIM, STORY_IMAGE_MAX_CHARS)
            if (!posterBitmap.isRecycled) posterBitmap.recycle()
            encoded to "image"
        } else {
            null to "video"
        }
    }

    private fun transcodeFullVideoToBudget(
        context: Context,
        uri: Uri,
        targetRawBytes: Long,
        maxRawBytes: Long
    ): ByteArray? {
        var durationMs = 0L
        var metaRotation = 0
        runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                metaRotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
            } finally {
                runCatching { retriever.release() }
            }
        }

        val probeExtractor = MediaExtractor()
        var videoFormat: MediaFormat? = null
        var videoTrackIdx = -1
        var audioFormat: MediaFormat? = null
        var audioTrackIdx = -1
        try {
            probeExtractor.setDataSource(context, uri, null)
            for (i in 0 until probeExtractor.trackCount) {
                val fmt = probeExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (videoTrackIdx < 0 && mime.startsWith("video/")) {
                    videoTrackIdx = i
                    videoFormat = fmt
                } else if (audioTrackIdx < 0 && mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to probe video for full transcode", e)
            runCatching { probeExtractor.release() }
            return null
        } finally {
            runCatching { probeExtractor.release() }
        }

        val srcVideoFmt = videoFormat ?: return null
        if (durationMs <= 0L && srcVideoFmt.containsKey(MediaFormat.KEY_DURATION)) {
            durationMs = (srcVideoFmt.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(0L)
        }
        val durationSec = (durationMs / 1000.0).coerceIn(1.0, 90.0)
        val srcW = if (srcVideoFmt.containsKey(MediaFormat.KEY_WIDTH)) srcVideoFmt.getInteger(MediaFormat.KEY_WIDTH) else 480
        val srcH = if (srcVideoFmt.containsKey(MediaFormat.KEY_HEIGHT)) srcVideoFmt.getInteger(MediaFormat.KEY_HEIGHT) else 640
        val trackRotation = if (srcVideoFmt.containsKey(MediaFormat.KEY_ROTATION)) {
            srcVideoFmt.getInteger(MediaFormat.KEY_ROTATION)
        } else {
            metaRotation
        }

        // Check audio track size so audio never crowds out full video duration
        var copyAudioTrack = false
        var audioBytesEstimate = 0L
        if (audioTrackIdx >= 0 && audioFormat != null) {
            val aMime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (aMime.equals("audio/mp4a-latm", ignoreCase = true) || aMime.startsWith("audio/mp4")) {
                val aExt = MediaExtractor()
                var totalAudioBytes = 0L
                runCatching {
                    aExt.setDataSource(context, uri, null)
                    aExt.selectTrack(audioTrackIdx)
                    val tmpBuf = ByteBuffer.allocate(64 * 1024)
                    val maxAudioAllowed = (targetRawBytes / 3L).coerceAtLeast(120_000L)
                    while (true) {
                        val sz = aExt.readSampleData(tmpBuf, 0)
                        if (sz < 0) break
                        totalAudioBytes += sz
                        if (totalAudioBytes > maxAudioAllowed) break
                        aExt.advance()
                    }
                    if (totalAudioBytes <= maxAudioAllowed) {
                        copyAudioTrack = true
                        audioBytesEstimate = totalAudioBytes
                    }
                }
                runCatching { aExt.release() }
            }
        }

        val maxDim = when {
            durationSec <= 12.0 -> 480
            durationSec <= 25.0 -> 360
            durationSec <= 45.0 -> 288
            else -> 240
        }
        val (scaledW, scaledH) = computeScaledDimensions(srcW, srcH, maxDim)
        val outW = ((scaledW + 8) / 16 * 16).coerceIn(160, 640)
        val outH = ((scaledH + 8) / 16 * 16).coerceIn(160, 640)

        val containerOverhead = 24_000L
        val availableVideoBytes = (targetRawBytes - audioBytesEstimate - containerOverhead).coerceAtLeast(220_000L)
        val initialBitrate = ((availableVideoBytes * 8.0) / durationSec).toInt().coerceIn(85_000, 900_000)

        for (scaleFactor in listOf(1.0, 0.72)) {
            val attemptBitrate = (initialBitrate * scaleFactor).toInt().coerceIn(72_000, 900_000)
            val attemptFile = File(context.cacheDir, "story_full_${System.currentTimeMillis()}.mp4")
            val ok = runCatching {
                runH264SurfaceTranscode(
                    context = context,
                    uri = uri,
                    videoTrackIdx = videoTrackIdx,
                    srcVideoFormat = srcVideoFmt,
                    audioTrackIdx = if (copyAudioTrack) audioTrackIdx else -1,
                    srcAudioFormat = if (copyAudioTrack) audioFormat else null,
                    outputFile = attemptFile,
                    outW = outW,
                    outH = outH,
                    bitrateBps = attemptBitrate,
                    fps = if (durationSec > 25.0) 20 else 24,
                    orientationHint = trackRotation
                )
            }.getOrDefault(false)
            if (ok && attemptFile.exists() && attemptFile.length() in 1L..maxRawBytes) {
                val bytes = runCatching { attemptFile.readBytes() }.getOrNull()
                runCatching { attemptFile.delete() }
                if (bytes != null && bytes.isNotEmpty()) {
                    return bytes
                }
            }
            runCatching { attemptFile.delete() }
        }
        return null
    }

    private fun runH264SurfaceTranscode(
        context: Context,
        uri: Uri,
        videoTrackIdx: Int,
        srcVideoFormat: MediaFormat,
        audioTrackIdx: Int,
        srcAudioFormat: MediaFormat?,
        outputFile: File,
        outW: Int,
        outH: Int,
        bitrateBps: Int,
        fps: Int,
        orientationHint: Int
    ): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var surfaceWrapper: StoryTranscodeSurfaceWrapper? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(context, uri, null)
            extractor.selectTrack(videoTrackIdx)

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            surfaceWrapper = StoryTranscodeSurfaceWrapper(inputSurface)
            surfaceWrapper.makeCurrent()

            val srcMime = srcVideoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            decoder = MediaCodec.createDecoderByType(srcMime)
            decoder.configure(srcVideoFormat, surfaceWrapper.decoderOutputSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                if (orientationHint == 90 || orientationHint == 180 || orientationHint == 270) {
                    setOrientationHint(orientationHint)
                }
            }

            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var pendingAudioFormat: MediaFormat? = srcAudioFormat

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var idleLoops = 0
            val timeoutUs = 10_000L

            while (!encoderDone) {
                var didWork = false
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        didWork = true
                        val inBuf = decoder.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                var decoderOutputAvailable = !decoderDone
                while (decoderOutputAvailable) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encoderInfo, 0L)
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        didWork = true
                        if (!muxerStarted) {
                            muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (audioTrackIdx >= 0 && pendingAudioFormat != null) {
                                runCatching {
                                    muxAudioTrack = muxer.addTrack(pendingAudioFormat!!)
                                }.onFailure { pendingAudioFormat = null }
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        didWork = true
                        val encBuf = encoder.getOutputBuffer(encOutIdx)
                        if (encBuf != null && (encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encoderInfo.size > 0 && muxerStarted && muxVideoTrack >= 0) {
                            encBuf.position(encoderInfo.offset)
                            encBuf.limit(encoderInfo.offset + encoderInfo.size)
                            muxer.writeSampleData(muxVideoTrack, encBuf, encoderInfo)
                        }
                        val isEos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if (isEos) {
                            encoderDone = true
                            break
                        }
                    }

                    if (encoderDone) break

                    val decOutIdx = decoder.dequeueOutputBuffer(decoderInfo, timeoutUs)
                    if (decOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        decoderOutputAvailable = false
                    } else if (decOutIdx >= 0) {
                        didWork = true
                        val doRender = decoderInfo.size > 0
                        decoder.releaseOutputBuffer(decOutIdx, doRender)
                        if (doRender) {
                            if (surfaceWrapper.awaitNewFrame()) {
                                surfaceWrapper.drawFrame()
                                surfaceWrapper.setPresentationTime(decoderInfo.presentationTimeUs * 1000L)
                                surfaceWrapper.swapBuffers()
                            }
                        }
                        if ((decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderDone = true
                            decoderOutputAvailable = false
                            encoder.signalEndOfInputStream()
                        }
                    } else if (decOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        didWork = true
                    }
                }

                if (decoderDone && !encoderDone) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encoderInfo, timeoutUs)
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        didWork = true
                        if (!muxerStarted) {
                            muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (audioTrackIdx >= 0 && pendingAudioFormat != null) {
                                runCatching {
                                    muxAudioTrack = muxer.addTrack(pendingAudioFormat!!)
                                }.onFailure { pendingAudioFormat = null }
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    } else if (encOutIdx >= 0) {
                        didWork = true
                        val encBuf = encoder.getOutputBuffer(encOutIdx)
                        if (encBuf != null && (encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encoderInfo.size > 0 && muxerStarted && muxVideoTrack >= 0) {
                            encBuf.position(encoderInfo.offset)
                            encBuf.limit(encoderInfo.offset + encoderInfo.size)
                            muxer.writeSampleData(muxVideoTrack, encBuf, encoderInfo)
                        }
                        val isEos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if (isEos) {
                            encoderDone = true
                        }
                    }
                }

                if (didWork) {
                    idleLoops = 0
                } else {
                    idleLoops++
                    if (idleLoops > 600) break
                }
            }

            if (muxerStarted && muxAudioTrack >= 0) {
                val audioExtractor = MediaExtractor()
                runCatching {
                    audioExtractor.setDataSource(context, uri, null)
                    audioExtractor.selectTrack(audioTrackIdx)
                    val aBuf = ByteBuffer.allocate(128 * 1024)
                    val aInfo = MediaCodec.BufferInfo()
                    while (true) {
                        val sz = audioExtractor.readSampleData(aBuf, 0)
                        if (sz < 0) break
                        aInfo.offset = 0
                        aInfo.size = sz
                        aInfo.presentationTimeUs = audioExtractor.sampleTime.coerceAtLeast(0L)
                        aInfo.flags = audioExtractor.sampleFlags
                        muxer.writeSampleData(muxAudioTrack, aBuf, aInfo)
                        audioExtractor.advance()
                    }
                }
                runCatching { audioExtractor.release() }
            }

            if (muxerStarted) {
                runCatching { muxer.stop() }
                muxerStarted = false
            }
            return encoderDone && outputFile.exists() && outputFile.length() > 0L
        } catch (e: Exception) {
            Log.w(TAG, "Full H.264 video transcode failed cleanly", e)
            return false
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { surfaceWrapper?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private class StoryTranscodeSurfaceWrapper(
        encoderInputSurface: Surface
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private val surfaceRef: Surface = encoderInputSurface
        private val frameLock = Object()
        @Volatile
        private var frameAvailable = false
        private val stMatrix = FloatArray(16)
        private val textureId: Int
        private val programId: Int
        private val posHandle: Int
        private val texHandle: Int
        private val stMatrixHandle: Int
        private val vertexBuffer: FloatBuffer
        val surfaceTexture: SurfaceTexture
        val decoderOutputSurface: Surface

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            require(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 display" }
            val version = IntArray(2)
            require(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "Unable to init EGL14" }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            require(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0))
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            require(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create EGLContext" }
            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surfaceRef, surfaceAttribs, 0)
            require(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create EGLSurface" }
            makeCurrent()

            val coords = floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            )
            vertexBuffer = ByteBuffer.allocateDirect(coords.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(coords)
                    position(0)
                }

            val vShader = """
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                uniform mat4 uSTMatrix;
                varying vec2 vTextureCoord;
                void main() {
                  gl_Position = aPosition;
                  vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """.trimIndent()
            val fShader = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                  gl_FragColor = texture2D(sTexture, vTextureCoord);
                }
            """.trimIndent()

            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vShader)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fShader)
            programId = GLES20.glCreateProgram().also { prog ->
                GLES20.glAttachShader(prog, vs)
                GLES20.glAttachShader(prog, fs)
                GLES20.glLinkProgram(prog)
            }
            posHandle = GLES20.glGetAttribLocation(programId, "aPosition")
            texHandle = GLES20.glGetAttribLocation(programId, "aTextureCoord")
            stMatrixHandle = GLES20.glGetUniformLocation(programId, "uSTMatrix")

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            surfaceTexture = SurfaceTexture(textureId).apply {
                setOnFrameAvailableListener {
                    synchronized(frameLock) {
                        frameAvailable = true
                        frameLock.notifyAll()
                    }
                }
            }
            decoderOutputSurface = Surface(surfaceTexture)
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            return shader
        }

        fun makeCurrent() {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        }

        fun awaitNewFrame(): Boolean {
            synchronized(frameLock) {
                val deadline = System.currentTimeMillis() + 1500L
                while (!frameAvailable) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) return false
                    frameLock.wait(waitMs)
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
            return true
        }

        fun drawFrame() {
            surfaceTexture.getTransformMatrix(stMatrix)
            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            vertexBuffer.position(0)
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(posHandle)

            vertexBuffer.position(2)
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(texHandle)

            GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun setPresentationTime(nsecs: Long) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nsecs)
        }

        fun swapBuffers() {
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            runCatching { decoderOutputSurface.release() }
            runCatching { surfaceTexture.release() }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            }
            runCatching { surfaceRef.release() }
        }
    }

    fun encodeAudioStoryDataUri(context: Context, uri: Uri): Pair<String?, String> {
        val rawMime = resolveAudioMimeType(context, uri)
        val directBytes = readBytesBounded(context, uri, MAX_STORY_AUDIO_RAW_BYTES)
        if (directBytes != null && directBytes.isNotEmpty()) {
            val encoded = "data:$rawMime;base64," + Base64.encodeToString(directBytes, Base64.NO_WRAP)
            if (encoded.length <= MAX_STORY_AUDIO_DATA_CHARS) {
                return encoded to "audio"
            }
        }

        // Attempt container remux trim into M4A/MP4 for AAC/MP4/ALAC audio tracks
        val trimmedFile = File(context.cacheDir, "story_audio_trim_${System.currentTimeMillis()}.m4a")
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(context, uri, null)
            muxer = MediaMuxer(trimmedFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var dstAudioIdx = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    val added = runCatching { muxer.addTrack(format) }.getOrNull()
                    if (added != null) {
                        dstAudioIdx = added
                        extractor.selectTrack(i)
                        break
                    }
                }
            }
            if (dstAudioIdx >= 0) {
                muxer.start()
                muxerStarted = true
                val byteBuffer = ByteBuffer.allocate(128 * 1024)
                val bufferInfo = MediaCodec.BufferInfo()
                var accumulatedBytes = 0L
                while (true) {
                    val sampleTrack = extractor.sampleTrackIndex
                    if (sampleTrack < 0) break
                    val sampleSize = extractor.readSampleData(byteBuffer, 0)
                    if (sampleSize < 0) break
                    if (accumulatedBytes + sampleSize > MAX_STORY_AUDIO_TRIM_BYTES) break
                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                    bufferInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstAudioIdx, byteBuffer, bufferInfo)
                    accumulatedBytes += sampleSize
                    extractor.advance()
                }
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                    muxerStarted = false
                }
                val bytes = trimmedFile.takeIf { it.exists() && it.length() in 1..MAX_STORY_AUDIO_RAW_BYTES }
                    ?.readBytes()
                if (bytes != null && bytes.isNotEmpty()) {
                    val encoded = "data:audio/mp4;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                    if (encoded.length <= MAX_STORY_AUDIO_DATA_CHARS) {
                        return encoded to "audio"
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio mux trim fallback to clip prefix", e)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
            runCatching { trimmedFile.delete() }
        }

        // Fallback: byte-bounded clip prefix for stream-friendly audio formats (MP3, AAC, OGG, WAV)
        val clipPrefix = readBytesPrefix(context, uri, MAX_STORY_AUDIO_TRIM_BYTES.toInt())
        if (clipPrefix != null && clipPrefix.isNotEmpty()) {
            val encoded = "data:$rawMime;base64," + Base64.encodeToString(clipPrefix, Base64.NO_WRAP)
            if (encoded.length <= MAX_STORY_AUDIO_DATA_CHARS) {
                return encoded to "audio"
            }
        }
        return null to "audio"
    }

    private fun resolveAudioMimeType(context: Context, uri: Uri): String {
        val resolverMime = runCatching { context.contentResolver.getType(uri).orEmpty().lowercase() }.getOrDefault("")
        if (resolverMime.startsWith("audio/")) return resolverMime
        val ext = resolveDisplayFileName(context, uri).substringAfterLast('.', "").lowercase()
        return when (ext) {
            "m4a", "aac", "mp4" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "amr" -> "audio/amr"
            else -> "audio/mpeg"
        }
    }

    private fun readBytesBounded(context: Context, uri: Uri, maxBytes: Int): ByteArray? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16_384)
                var total = 0
                while (true) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) return@use null
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
        }.getOrNull()
    }

    private fun readBytesPrefix(context: Context, uri: Uri, maxBytes: Int): ByteArray? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16_384)
                var remaining = maxBytes
                while (remaining > 0) {
                    val read = stream.read(chunk, 0, minOf(chunk.size, remaining))
                    if (read <= 0) break
                    buffer.write(chunk, 0, read)
                    remaining -= read
                }
                buffer.toByteArray()
            }
        }.getOrNull()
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
            val effectiveMinDim = minOf(minMaxDim, 96)
            var maxDim = initialMaxDim
            var bestCandidate: String? = null
            val baos = ByteArrayOutputStream(24_576)
            while (maxDim >= effectiveMinDim) {
                val (targetW, targetH) = computeScaledDimensions(original.width, original.height, maxDim)
                val scaled = if (targetW == original.width && targetH == original.height) {
                    original
                } else {
                    Bitmap.createScaledBitmap(original, targetW, targetH, true)
                }
                val jpegReady = ensureOpaqueBitmapForJpeg(scaled)
                var quality = 78
                while (quality >= 14) {
                    baos.reset()
                    jpegReady.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                    val candidate = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    if (bestCandidate == null || candidate.length < bestCandidate.length) {
                        bestCandidate = candidate
                    }
                    if (candidate.length <= maxChars) {
                        if (jpegReady !== scaled && !jpegReady.isRecycled) jpegReady.recycle()
                        if (scaled !== original && !scaled.isRecycled) scaled.recycle()
                        return candidate
                    }
                    quality -= 16
                }
                if (jpegReady !== scaled && !jpegReady.isRecycled) jpegReady.recycle()
                if (scaled !== original && !scaled.isRecycled) scaled.recycle()
                val nextDim = (maxDim * 2) / 3
                if (nextDim >= maxDim) break
                maxDim = nextDim
            }
            bestCandidate?.takeIf { it.length <= maxChars * 2 }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compress bitmap media", e)
            null
        }
    }

    private fun ensureOpaqueBitmapForJpeg(bitmap: Bitmap): Bitmap {
        val soft = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
        if (!soft.hasAlpha()) return soft
        val flattened = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(flattened)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(soft, 0f, 0f, null)
        if (soft !== bitmap && !soft.isRecycled) soft.recycle()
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
