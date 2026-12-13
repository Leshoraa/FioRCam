/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.model

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * VideoAutoCompressor - Post-record hardware H.264 re-encoder.
 *
 * Re-encodes recorded MP4s with MTK High Profile (CABAC), VBR, and 5-second
 * GOP while preserving original resolution, frame timestamps, zero B-frames,
 * and lossless AAC audio passthrough. Replaces the source file only when the
 * output is valid and at least 8% smaller.
 */
object VideoAutoCompressor {
    private const val TAG = "FioRCamCompress"

    data class Result(
        val file: File,
        val originalBytes: Long,
        val finalBytes: Long,
        val compressed: Boolean
    )

    /**
     * compressInPlace() - Transcode sourceFile to a temporary MP4 and swap in.
     * @sourceFile: Recorded MP4 file on disk.
     * @onProgress: Optional callback reporting normalized progress in [0, 1].
     *
     * Context: Blocking; call from a background worker thread.
     * Return: Result describing final file path, byte counts, and whether the
     *         compressed output replaced sourceFile.
     */
    fun compressInPlace(sourceFile: File, onProgress: ((Float) -> Unit)? = null): Result {
        val origSize = sourceFile.length()
        if (!sourceFile.exists() || origSize < 120_000L) {
            return Result(sourceFile, origSize, origSize, false)
        }

        val tmpFile = File(sourceFile.parentFile, "${sourceFile.nameWithoutExtension}_opt.mp4")
        if (tmpFile.exists()) tmpFile.delete()

        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null

        try {
            extractor = MediaExtractor().apply { setDataSource(sourceFile.absolutePath) }

            var videoTrack = -1
            var audioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrack < 0) {
                    audioTrack = i
                    audioFormat = fmt
                }
            }

            if (videoTrack < 0 || videoFormat == null) {
                return Result(sourceFile, origSize, origSize, false)
            }

            val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else 1L
            val fps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(15, 60)
            } else 30

            val maxDim = maxOf(width, height)
            val fpsBoost = if (fps >= 45) 1.35f else 1.0f
            val baseBitrate = when {
                maxDim >= 1920 -> 2_200_000
                maxDim >= 1280 -> 1_400_000
                else -> 800_000
            }
            val targetBitrate = (baseBitrate * fpsBoost).toInt()

            val enc = try {
                MediaCodec.createByCodecName("OMX.MTK.VIDEO.ENCODER.AVC")
            } catch (_: Exception) {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            encoder = enc

            val colorFormat = pickEncoderColorFormat(enc)
            val encFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                width,
                height
            ).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                /* High Profile CABAC yields ~25-35% smaller output at equal quality. */
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    if (width >= 1920) MediaCodecInfo.CodecProfileLevel.AVCLevel4
                    else MediaCodecInfo.CodecProfileLevel.AVCLevel31
                )
            }
            try {
                enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Exception) {
                encFormat.setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                )
                enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            enc.start()

            val decMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
            val dec = MediaCodec.createDecoderByType(decMime)
            decoder = dec
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            dec.configure(videoFormat, null, null, 0)
            dec.start()

            muxer = MediaMuxer(
                tmpFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            ).apply {
                setOrientationHint(rotation)
            }

            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var muxerStarted = false
            var videoSamples = 0
            var lastVideoPts = -1L

            extractor.selectTrack(videoTrack)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decodeDone = false
            var encodeDone = false
            var idleLoops = 0

            while (!encodeDone) {
                var didWork = false
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        didWork = true
                        val inBuf = dec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(
                                inIdx,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime
                            dec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                if (!decodeDone) {
                    val outIdx = dec.dequeueOutputBuffer(decInfo, 5_000)
                    if (outIdx >= 0) {
                        didWork = true
                        val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decInfo.size > 0) {
                            val decBuf = dec.getOutputBuffer(outIdx)!!
                            decBuf.position(decInfo.offset)
                            decBuf.limit(decInfo.offset + decInfo.size)

                            val encInIdx = enc.dequeueInputBuffer(20_000)
                            if (encInIdx >= 0) {
                                val encInBuf = enc.getInputBuffer(encInIdx)!!
                                encInBuf.clear()
                                val toCopy = minOf(decInfo.size, encInBuf.remaining())
                                val oldLimit = decBuf.limit()
                                decBuf.limit(decInfo.offset + toCopy)
                                encInBuf.put(decBuf)
                                decBuf.limit(oldLimit)
                                enc.queueInputBuffer(
                                    encInIdx,
                                    0,
                                    toCopy,
                                    decInfo.presentationTimeUs,
                                    0
                                )
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            val eosIdx = enc.dequeueInputBuffer(30_000)
                            if (eosIdx >= 0) {
                                enc.queueInputBuffer(
                                    eosIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                            }
                            decodeDone = true
                        }
                    }
                }

                var draining = true
                while (draining) {
                    val outIdx = enc.dequeueOutputBuffer(encInfo, 5_000)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            didWork = true
                            if (!muxerStarted) {
                                muxVideoTrack = muxer.addTrack(enc.outputFormat)
                                if (audioTrack >= 0 && audioFormat != null) {
                                    muxAudioTrack = muxer.addTrack(audioFormat)
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            didWork = true
                            val outBuf = enc.getOutputBuffer(outIdx)
                            val isConfig =
                                (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isEos =
                                (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (outBuf != null && encInfo.size > 0 && !isConfig && muxerStarted) {
                                if (encInfo.presentationTimeUs <= lastVideoPts) {
                                    encInfo.presentationTimeUs = lastVideoPts + 1000L
                                }
                                lastVideoPts = encInfo.presentationTimeUs
                                outBuf.position(encInfo.offset)
                                outBuf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxVideoTrack, outBuf, encInfo)
                                videoSamples++
                                if (onProgress != null && durationUs > 1L) {
                                    val frac = (encInfo.presentationTimeUs.toFloat() / durationUs)
                                        .coerceIn(0f, 1f)
                                    onProgress(frac)
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if (isEos) {
                                encodeDone = true
                                draining = false
                            }
                        }
                    }
                }

                /* Guard against OMX EOS stalls on long clips. */
                if (didWork) {
                    idleLoops = 0
                } else if (++idleLoops > 120) {
                    Log.w(
                        TAG,
                        "Compressor watchdog exit (in=$inputDone, dec=$decodeDone, samples=$videoSamples)"
                    )
                    break
                }
            }

            /* Direct AAC track copy avoids generational audio re-encoding loss. */
            if (muxerStarted && audioTrack >= 0 && muxAudioTrack >= 0) {
                extractor.unselectTrack(videoTrack)
                extractor.selectTrack(audioTrack)
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val audioBuf = ByteBuffer.allocate(64 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                var lastAudioPts = -1L
                while (true) {
                    val sampleSize = extractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    var pts = extractor.sampleTime
                    if (pts <= lastAudioPts) pts = lastAudioPts + 1000L
                    lastAudioPts = pts
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = pts
                    audioInfo.flags = extractor.sampleFlags
                    audioBuf.position(0)
                    audioBuf.limit(sampleSize)
                    muxer.writeSampleData(muxAudioTrack, audioBuf, audioInfo)
                    extractor.advance()
                }
            }

            if (muxerStarted && videoSamples > 0) {
                muxer.stop()
            }
            muxer.release()
            muxer = null

            val newSize = tmpFile.length()
            if (tmpFile.exists() && newSize > 10_000L && newSize < (origSize * 0.92).toLong()) {
                if (sourceFile.delete() && tmpFile.renameTo(sourceFile)) {
                    return Result(sourceFile, origSize, newSize, true)
                }
            }
            tmpFile.delete()
            return Result(sourceFile, origSize, origSize, false)
        } catch (e: Exception) {
            Log.w(TAG, "Auto-compress skipped, keeping original", e)
            tmpFile.delete()
            return Result(sourceFile, origSize, origSize, false)
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }

    private fun pickEncoderColorFormat(codec: MediaCodec): Int {
        val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        for (cf in caps.colorFormats) {
            if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) return cf
        }
        for (cf in caps.colorFormats) {
            if (cf == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) return cf
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
    }
}
