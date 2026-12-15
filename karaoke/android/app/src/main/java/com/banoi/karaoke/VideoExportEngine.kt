// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\VideoExportEngine.kt
package com.banoi.karaoke

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.nio.ByteBuffer

object VideoExportEngine {

    private const val WIDTH = 1920
    private const val HEIGHT = 1080
    private const val FPS = 30
    private const val VIDEO_BITRATE = 8_000_000
    private const val TIMEOUT_US = 10_000L

    fun getMediaDurationMs(ctx: Context, uri: Uri): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            mmr.release()
        }
    }

    fun getAudioDurationMs(ctx: Context, audioUri: Uri): Long {
        val d = getMediaDurationMs(ctx, audioUri)
        return if (d > 0L) d else 180_000L
    }

    fun exportKaraokeMp4(
        ctx: Context,
        audioUri: Uri,
        mediaItems: List<MediaItem>,
        lyrics: List<LyricLine>,
        songTitle: String,
        effect: SlideEffect,
        colorStyle: KaraokeColorStyle = KaraokeColorStyle.BLUE_WHITE,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Uri {
        onProgress(2, "Đang chuẩn bị ảnh & video 1080p...")
        val durationMs = getAudioDurationMs(ctx, audioUri).coerceIn(5_000L, 900_000L)

        val photoCount = mediaItems.count { !it.isVideo }.coerceAtLeast(1)
        val defaultPhotoMs = (durationMs / mediaItems.size.coerceAtLeast(1)).coerceIn(5000L, 8000L)

        val slides = mutableListOf<SlideSource>()
        for (item in mediaItems) {
            if (item.isVideo) {
                val clipDur = (if (item.durationMs > 0L) item.durationMs else getMediaDurationMs(ctx, item.uri))
                    .coerceIn(2500L, 15_000L)
                try {
                    slides.add(SlideSource.VideoSource(ctx, item.uri, WIDTH, HEIGHT, clipDur))
                } catch (_: Exception) {
                }
            } else {
                val bmp = loadScaledBitmap(ctx, item.uri, WIDTH, HEIGHT)
                if (bmp != null) {
                    val photoDur = if (photoCount == mediaItems.size) defaultPhotoMs else 6000L
                    slides.add(SlideSource.PhotoSource(bmp, photoDur))
                }
            }
        }
        if (slides.isEmpty()) {
            throw IllegalStateException("Không đọc được ảnh hoặc video nào để tạo Karaoke")
        }

        val tempVideoOnly = File(ctx.cacheDir, "karaoke_video_${System.currentTimeMillis()}.mp4")
        val tempAacAudio = File(ctx.cacheDir, "karaoke_audio_${System.currentTimeMillis()}.m4a")
        val tempFinalMp4 = File(ctx.cacheDir, "karaoke_final_${System.currentTimeMillis()}.mp4")

        try {
            // Step 1: Prepare AAC audio track (fast copy if already AAC, transcode if MP3/WAV)
            onProgress(8, "Đang xử lý âm thanh bài hát...")
            val readyAudioFile = ensureAacAudioFile(ctx, audioUri, tempAacAudio)

            // Step 2: Render 1080p frames on Hardware Canvas -> Hardware H.264 MediaCodec
            val renderer = KaraokeFrameRenderer(
                width = WIDTH,
                height = HEIGHT,
                slides = slides,
                lyrics = lyrics,
                songTitle = songTitle,
                effect = effect,
                colorStyle = colorStyle
            )

            encodeVideoTrack(renderer, durationMs, tempVideoOnly) { vidPct ->
                val overall = 15 + (vidPct * 0.75f).toInt()
                onProgress(overall.coerceIn(15, 90), "Đang tạo video Full HD 1080p... $overall%")
            }

            // Step 3: Mux H.264 video + AAC audio into final MP4
            onProgress(93, "Đang ghép nhạc và hình ảnh...")
            muxVideoAndAudio(tempVideoOnly, readyAudioFile, tempFinalMp4)

            // Step 4: Save to Movies/KaraokeCuaBa in Gallery
            onProgress(97, "Đang lưu vào Thư viện ảnh...")
            val savedUri = saveMp4ToGallery(ctx, tempFinalMp4, songTitle)
            onProgress(100, "Hoàn thành! Video Full HD 1080p đã lưu vào Thư viện.")
            return savedUri
        } finally {
            slides.forEach { it.release() }
            tempVideoOnly.delete()
            tempAacAudio.delete()
            tempFinalMp4.delete()
        }
    }

    private fun encodeVideoTrack(
        renderer: KaraokeFrameRenderer,
        durationMs: Long,
        outFile: File,
        onPercent: (Int) -> Unit
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        var writtenFrames = 0L
        val bufferInfo = MediaCodec.BufferInfo()

        val totalFrames = ((durationMs * FPS) / 1000L).toInt().coerceAtLeast(1)
        var lastReportedPct = -1

        fun drain(endOfStream: Boolean) {
            while (true) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) TIMEOUT_US else 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encodedData = encoder.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted
                        ) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            // Stamp exact 30fps PTS so fast GPU rendering stays 100% synced with audio & lyrics
                            bufferInfo.presentationTimeUs = (writtenFrames * 1_000_000L) / FPS
                            writtenFrames++
                            muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        try {
            for (frameIdx in 0 until totalFrames) {
                val timeMs = (frameIdx * 1000L) / FPS
                val canvas = inputSurface.lockHardwareCanvas()
                try {
                    renderer.drawFrame(canvas, timeMs)
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                drain(false)

                val pct = ((frameIdx + 1) * 100) / totalFrames
                if (pct != lastReportedPct) {
                    lastReportedPct = pct
                    onPercent(pct)
                }
            }

            encoder.signalEndOfInputStream()
            drain(true)
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            encoder.release()
            inputSurface.release()
            if (muxerStarted && trackIndex >= 0) {
                try { muxer.stop() } catch (_: Exception) {}
            }
            muxer.release()
        }
    }

    private fun ensureAacAudioFile(ctx: Context, audioUri: Uri, outM4a: File): File {
        val extractor = MediaExtractor()
        extractor.setDataSource(ctx, audioUri, null)
        var audioTrackIdx = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                inputFormat = fmt
                break
            }
        }
        if (audioTrackIdx == -1 || inputFormat == null) {
            extractor.release()
            throw IllegalStateException("File nhạc không có âm thanh hợp lệ")
        }

        val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: ""
        extractor.selectTrack(audioTrackIdx)

        // Fast path: already AAC -> copy directly into M4A
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            val muxer = MediaMuxer(outM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val dstTrack = muxer.addTrack(inputFormat)
            muxer.start()
            val buf = ByteBuffer.allocate(256 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(dstTrack, buf, info)
                extractor.advance()
            }
            muxer.stop()
            muxer.release()
            extractor.release()
            return outM4a
        }

        // Transcode MP3/WAV/OGG -> AAC 128kbps
        val sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val decoder = MediaCodec.createDecoderByType(mime)
        decoder.configure(inputFormat, null, null, 0)
        decoder.start()

        val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()

        val muxer = MediaMuxer(outM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxTrack = -1
        var muxStarted = false

        val decInfo = MediaCodec.BufferInfo()
        val encInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var decodeDone = false
        var encodeDone = false

        try {
            while (!encodeDone) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decodeDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val pcmBuf = decoder.getOutputBuffer(outIdx)!!
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decInfo.size > 0 || isEos) {
                            var offset = decInfo.offset
                            var remaining = decInfo.size
                            if (remaining == 0 && isEos) {
                                val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                                if (encInIdx >= 0) {
                                    encoder.queueInputBuffer(encInIdx, 0, 0, decInfo.presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                }
                            } else {
                                while (remaining > 0) {
                                    val encInIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                                    if (encInIdx >= 0) {
                                        val encInBuf = encoder.getInputBuffer(encInIdx)!!
                                        encInBuf.clear()
                                        val chunk = minOf(remaining, encInBuf.remaining())
                                        pcmBuf.position(offset)
                                        pcmBuf.limit(offset + chunk)
                                        encInBuf.put(pcmBuf)
                                        offset += chunk
                                        remaining -= chunk
                                        val flags = if (isEos && remaining == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                                        encoder.queueInputBuffer(encInIdx, 0, chunk, decInfo.presentationTimeUs, flags)
                                    }
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) decodeDone = true
                    }
                }

                while (true) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, 0L)
                    if (encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        muxTrack = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxStarted = true
                    } else if (encOutIdx >= 0) {
                        val encBuf = encoder.getOutputBuffer(encOutIdx)
                        if (encBuf != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                            encBuf.position(encInfo.offset)
                            encBuf.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxTrack, encBuf, encInfo)
                        }
                        encoder.releaseOutputBuffer(encOutIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encodeDone = true
                            break
                        }
                    }
                }
            }
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            decoder.release()
            try { encoder.stop() } catch (_: Exception) {}
            encoder.release()
            extractor.release()
            if (muxStarted) {
                try { muxer.stop() } catch (_: Exception) {}
            }
            muxer.release()
        }
        return outM4a
    }

    private fun muxVideoAndAudio(videoFile: File, audioFile: File, outFile: File) {
        val vExtractor = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
        val aExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        vExtractor.selectTrack(0)
        aExtractor.selectTrack(0)

        val vTrack = muxer.addTrack(vExtractor.getTrackFormat(0))
        val aTrack = muxer.addTrack(aExtractor.getTrackFormat(0))
        muxer.start()

        val buf = ByteBuffer.allocate(512 * 1024)
        val info = MediaCodec.BufferInfo()

        while (true) {
            val sz = vExtractor.readSampleData(buf, 0)
            if (sz < 0) break
            info.offset = 0
            info.size = sz
            info.presentationTimeUs = vExtractor.sampleTime
            info.flags = vExtractor.sampleFlags
            muxer.writeSampleData(vTrack, buf, info)
            vExtractor.advance()
        }

        while (true) {
            val sz = aExtractor.readSampleData(buf, 0)
            if (sz < 0) break
            info.offset = 0
            info.size = sz
            info.presentationTimeUs = aExtractor.sampleTime
            info.flags = aExtractor.sampleFlags
            muxer.writeSampleData(aTrack, buf, info)
            aExtractor.advance()
        }

        muxer.stop()
        muxer.release()
        vExtractor.release()
        aExtractor.release()
    }

    private fun saveMp4ToGallery(ctx: Context, srcFile: File, songTitle: String): Uri {
        val safeName = songTitle.replace(Regex("[^\\p{L}\\p{N}_ -]"), "").trim().ifEmpty { "Karaoke_Cua_Ba" }
        val fileName = "${safeName}_${System.currentTimeMillis() / 1000}.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/KaraokeCuaBa")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Không lưu được video vào Thư viện")

        resolver.openOutputStream(uri)?.use { out ->
            srcFile.inputStream().use { inp -> inp.copyTo(out) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        return uri
    }

    private fun loadScaledBitmap(ctx: Context, uri: Uri, targetW: Int, targetH: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / sample > targetW * 2 || opts.outHeight / sample > targetH * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val rotation = readExifRotation(ctx, uri)
            if (rotation == 0) return raw
            val m = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (rotated != raw) raw.recycle()
            rotated
        } catch (_: Exception) {
            null
        }
    }

    private fun readExifRotation(ctx: Context, uri: Uri): Int {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }
}
