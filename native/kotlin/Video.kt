package com.carlospeter.ytdrive

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import com.carlospeter.ytdrive.core.CodecException
import com.carlospeter.ytdrive.core.FPS
import com.carlospeter.ytdrive.core.Profile
import com.carlospeter.ytdrive.core.renderRow
import java.io.FileDescriptor
import java.nio.ByteBuffer

private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
private const val STALL_MS = 30_000L

fun encoderFor(p: Profile): String? =
    MediaCodecList(MediaCodecList.REGULAR_CODECS)
        .findEncoderForFormat(MediaFormat.createVideoFormat(AVC, p.width, p.height))

/** Hardware H.264 writer. Holds no frames of its own: each one is painted straight into the codec. */
class VideoWriter(private val p: Profile, fd: FileDescriptor) {
    private val name = encoderFor(p) ?: throw CodecException("This phone cannot encode ${p.height}p video")
    private var codec = MediaCodec.createByCodecName(name)
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var frames = 0L
    private var ended = false
    private val line = ByteArray(p.width)
    private val grey = ByteArray(p.width * 2) { 128.toByte() }

    init {
        try {
            configure(true)
        } catch (e: Exception) {
            codec.release()
            codec = MediaCodec.createByCodecName(name)
            configure(false)
        }
        codec.start()
    }

    private fun configure(high: Boolean) {
        val caps = codec.codecInfo.getCapabilitiesForType(AVC)
        val format = MediaFormat.createVideoFormat(AVC, p.width, p.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, caps.videoCapabilities.bitrateRange.clamp(p.bitrate))
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (high) {
                val level = caps.profileLevels
                    .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                    .maxOfOrNull { it.level }
                if (level != null) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, level)
                }
            }
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    private fun inputIndex(): Int {
        val start = System.currentTimeMillis()
        while (true) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) return i
            drain()
            if (System.currentTimeMillis() - start > STALL_MS) throw CodecException("The video encoder stopped responding")
        }
    }

    fun write(raw: ByteArray, cols: Int, rows: Int) {
        val i = inputIndex()
        val image = codec.getInputImage(i) ?: throw CodecException("Encoder gives no input image")
        val cellW = p.width / cols
        val cellH = p.height / rows
        val y = image.planes[0]
        for (r in 0 until rows) {
            renderRow(raw, cols, r, cellW, line)
            for (k in 0 until cellH) {
                y.buffer.position((r * cellH + k) * y.rowStride)
                y.buffer.put(line, 0, p.width)
            }
        }
        for (n in 1..2) {
            val plane = image.planes[n]
            val buf: ByteBuffer = plane.buffer
            val length = (p.width / 2 - 1) * plane.pixelStride + 1
            for (row in 0 until p.height / 2) {
                buf.position(row * plane.rowStride)
                buf.put(grey, 0, minOf(length, buf.remaining()))
            }
        }
        codec.queueInputBuffer(i, 0, p.width * p.height * 3 / 2, frames * 1_000_000 / FPS, 0)
        frames++
        drain()
    }

    private fun drain(waitUs: Long = 0) {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, waitUs)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (i >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    muxer.writeSampleData(track, codec.getOutputBuffer(i)!!, info)
                }
                codec.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    ended = true
                    return
                }
            } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }

    fun finish() {
        codec.queueInputBuffer(inputIndex(), 0, 0, frames * 1_000_000 / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val start = System.currentTimeMillis()
        while (!ended) {
            drain(10_000)
            if (System.currentTimeMillis() - start > STALL_MS) throw CodecException("The video encoder did not finish")
        }
        muxer.stop()
    }

    fun release() {
        try {
            codec.release()
        } catch (_: Exception) {
        }
        try {
            muxer.release()
        } catch (_: Exception) {
        }
    }
}

class LumaFrame(
    val data: ByteArray, val stride: Int,
    val left: Int, val top: Int, val width: Int, val height: Int,
)

/** Decodes every frame of a video in order. [onFrame] gets (frame, progress 0..1) and returns false to stop. */
fun readVideo(c: Context, uri: Uri, onFrame: (LumaFrame, Float) -> Boolean) {
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(c, uri, null)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
        } ?: throw CodecException("No video track found")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec = decoder
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        decoder.configure(format, null, null, 0)
        decoder.start()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var data = ByteArray(0)
        var lastOutput = System.currentTimeMillis()
        while (true) {
            if (!inputDone) {
                val i = decoder.dequeueInputBuffer(5_000)
                if (i >= 0) {
                    val size = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(i, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val o = decoder.dequeueOutputBuffer(info, 5_000)
            if (o >= 0) {
                lastOutput = System.currentTimeMillis()
                var more = true
                if (info.size > 0) {
                    val image = decoder.getOutputImage(o) ?: throw CodecException("Decoder gives no image")
                    val plane = image.planes[0]
                    val crop = image.cropRect
                    val buf = plane.buffer
                    var stride = plane.rowStride
                    if (plane.pixelStride == 1) {
                        if (data.size < buf.remaining()) data = ByteArray(buf.remaining())
                        buf.get(data, 0, buf.remaining())
                    } else {
                        // 10-bit output: keep the high byte of each sample.
                        val step = plane.pixelStride
                        stride = image.width
                        if (data.size < image.width * image.height) data = ByteArray(image.width * image.height)
                        for (row in 0 until image.height) for (x in 0 until image.width) {
                            data[row * stride + x] = buf.get(row * plane.rowStride + x * step + 1)
                        }
                    }
                    val frame = LumaFrame(data, stride, crop.left, crop.top, crop.width(), crop.height())
                    image.close()
                    val progress = if (duration > 0) info.presentationTimeUs.toFloat() / duration else 0f
                    more = onFrame(frame, progress.coerceIn(0f, 1f))
                }
                decoder.releaseOutputBuffer(o, false)
                if (!more || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            } else if (System.currentTimeMillis() - lastOutput > STALL_MS) {
                throw CodecException("The video decoder stopped responding")
            }
        }
    } finally {
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        extractor.release()
    }
}
