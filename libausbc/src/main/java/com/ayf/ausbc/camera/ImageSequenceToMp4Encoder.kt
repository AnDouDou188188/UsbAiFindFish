package com.ayf.ausbc.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import com.ayf.ausbc.utils.Logger

/**
 * 用 MediaCodec + MediaMuxer 把 Bitmap 序列实时编码成 MP4（H.264）
 * ================================================================
 * ★ 不需要 MediaProjection，不弹授权框
 * ★ 每来一帧 Bitmap 就实时编码，内存占用低
 * ★ 输出 NV12 (COLOR_FormatYUV420SemiPlanar) 输入给编码器
 * ================================================================
 */
class ImageSequenceToMp4Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int = 10,
    private val bitrate: Int = 4_000_000
) {
    companion object {
        private const val TAG = "SeqToMp4"
        private const val MIME = "video/avc"
        private const val I_FRAME_INTERVAL = 1
        private const val TIMEOUT_US = 10_000L
    }

    private var mEncoder: MediaCodec? = null
    private var mMuxer: MediaMuxer? = null
    private var mTrackIndex = -1
    private var mMuxerStarted = false
    private var mTotalFrames = 0

    /** 录制起点（纳秒）：PTS 按真实经过时间生成，保证成片时长与实际录制一致 */
    private var mStartNano = 0L
    /** 上一帧 PTS（微秒）：保证严格单调递增，避免播放器解析异常 */
    private var mLastPtsUs = -1L

    private var mYuvBuffer: ByteArray? = null
    private var mArgbBuffer: IntArray? = null
    private var mScaledBitmap: Bitmap? = null
    private var mScaledCanvas: Canvas? = null

    /**
     * 开始一段新视频。返回是否成功。
     */
    fun start(outputPath: String): Boolean {
        try {
            releaseAll()

            // 1. 配置编码器
            val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
            }
            val codec = MediaCodec.createEncoderByType(MIME)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            mEncoder = codec

            // 2. 创建 muxer
            mMuxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            mMuxerStarted = false
            mTrackIndex = -1
            mTotalFrames = 0
            mStartNano = System.nanoTime()
            mLastPtsUs = -1L

            // 3. 预分配缓冲
            mYuvBuffer = ByteArray(width * height * 3 / 2)
            mArgbBuffer = IntArray(width * height)

            Logger.i(TAG, "start: $width x $height @ ${fps}fps, $outputPath")
            return true
        } catch (e: Throwable) {
            Logger.e(TAG, "start failed", e)
            releaseAll()
            return false
        }
    }

    /**
     * 编码一帧（bitmap 自动缩放到 encoder 尺寸）
     */
    fun encodeFrame(bitmap: Bitmap) {
        val codec = mEncoder ?: return
        val yuv = mYuvBuffer ?: return
        val argb = mArgbBuffer ?: return

        try {
            // 缩放（如需要）
            val src: Bitmap = if (bitmap.width == width && bitmap.height == height) {
                bitmap
            } else {
                val cached = mScaledBitmap?.takeIf {
                    it.width == width && it.height == height
                } ?: run {
                    mScaledBitmap?.recycle()
                    val newBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    mScaledBitmap = newBmp
                    mScaledCanvas = Canvas(newBmp)
                    newBmp
                }
                mScaledCanvas!!.drawBitmap(
                    bitmap, null, Rect(0, 0, width, height), null
                )
                cached
            }

            // ARGB -> NV12
            src.getPixels(argb, 0, width, 0, 0, width, height)
            argbToNv12(argb, yuv, width, height)

            // 喂给 codec
            val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inputIndex < 0) {
                Logger.w(TAG, "input buffer not ready, skip")
                return
            }
            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return
            inputBuffer.clear()
            inputBuffer.put(yuv)
            // ★ 关键修复：PTS 取真实经过时间，而非“帧序号 ÷ 固定帧率”推算——
            //   合成+编码在手机上耗时可能超过 100ms 帧间隔，原实现丢一帧就短一截，
            //   成片被压缩成“帧数/10 秒”，与界面计时（设置的录像时长）严重不符
            val elapsedUs = (System.nanoTime() - mStartNano) / 1_000L
            val ptsUs = if (elapsedUs > mLastPtsUs) elapsedUs else mLastPtsUs + 1L
            mLastPtsUs = ptsUs
            codec.queueInputBuffer(inputIndex, 0, yuv.size, ptsUs, 0)
            mTotalFrames++

            drainOutput(endOfStream = false)
        } catch (e: Throwable) {
            Logger.e(TAG, "encodeFrame failed", e)
        }
    }

    /**
     * 结束视频，返回是否成功。成功后自动清理资源。
     */
    fun stop(): Boolean {
        val codec = mEncoder ?: return false
        try {
            val inputIndex = codec.dequeueInputBuffer(50_000)
            if (inputIndex >= 0) {
                codec.queueInputBuffer(
                    inputIndex, 0, 0, 0,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainOutput(endOfStream = true)
            return true
        } catch (e: Throwable) {
            Logger.e(TAG, "stop failed", e)
            return false
        } finally {
            releaseAll()
        }
    }

    fun cancel() {
        releaseAll()
    }

    fun getTotalFrames(): Int = mTotalFrames

    // ============================================================
    // 内部
    // ============================================================
    private fun drainOutput(endOfStream: Boolean) {
        val codec = mEncoder ?: return
        val muxer = mMuxer ?: return
        val info = MediaCodec.BufferInfo()

        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    // 结束流时继续等，让编码器把剩余帧吐出来
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!mMuxerStarted) {
                        mTrackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        mMuxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            // 编码器配置数据（SPS/PPS）不需要单独写给 muxer
                            info.size = 0
                        }
                        if (info.size > 0 && mMuxerStarted) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(mTrackIndex, outBuf, info)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        return
                    }
                }
                else -> {
                    // INFO_OUTPUT_BUFFERS_CHANGED 等，忽略
                }
            }
        }
    }

    private fun releaseAll() {
        try { mEncoder?.stop() } catch (_: Throwable) {}
        try { mEncoder?.release() } catch (_: Throwable) {}
        mEncoder = null

        if (mMuxerStarted) {
            try { mMuxer?.stop() } catch (_: Throwable) {}
        }
        try { mMuxer?.release() } catch (_: Throwable) {}
        mMuxer = null
        mMuxerStarted = false
        mTrackIndex = -1

        mScaledBitmap?.recycle()
        mScaledBitmap = null
        mScaledCanvas = null
        mYuvBuffer = null
        mArgbBuffer = null
    }

    // ============================================================
    // ARGB -> NV12 (COLOR_FormatYUV420SemiPlanar)
    //   Y: w*h 字节
    //   UV 交错：w/2 * h/2 对，U 在前 V 在后
    // ============================================================
    private fun argbToNv12(argb: IntArray, out: ByteArray, w: Int, h: Int) {
        // Y plane
        var yIdx = 0
        for (j in 0 until h) {
            val rowStart = j * w
            for (i in 0 until w) {
                val c = argb[rowStart + i]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[yIdx++] = y.coerceIn(0, 255).toByte()
            }
        }
        // UV plane
        var uvIdx = w * h
        for (j in 0 until h step 2) {
            for (i in 0 until w step 2) {
                val c = argb[j * w + i]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                out[uvIdx++] = u.coerceIn(0, 255).toByte()
                out[uvIdx++] = v.coerceIn(0, 255).toByte()
            }
        }
    }
}