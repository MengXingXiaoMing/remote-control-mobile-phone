package com.remotecontrol

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * H.264 Annex-B 解码：MediaCodec 直接把画面渲染到 TextureView 的 Surface。
 * 输入是完整的 access unit（含 AUD / SPS / PPS / slice），从关键帧开始喂。
 */
class H264Decoder(
    private val surface: Surface,
    private var width: Int,
    private var height: Int,
    private val onFrame: () -> Unit
) {
    companion object {
        private const val TAG = "H264Decoder"
    }

    private var codec: MediaCodec? = null
    private var configured = false
    private var waitingKeyFrame = true
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var ptsUs = 0L

    @Synchronized
    fun feed(data: ByteArray) {
        if (data.isEmpty()) return

        var isKey = false
        var i = 0
        while (i + 3 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                val sc = when {
                    data[i + 2].toInt() == 1 -> 3
                    data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> 4
                    else -> 0
                }
                if (sc == 0) {
                    i++
                    continue
                }
                val start = i + sc
                if (start >= data.size) break
                val type = data[start].toInt() and 0x1F
                if (type == 5) isKey = true
                if (type == 7 || type == 8) {
                    // 找到这个 NAL 的结尾（下一个起始码）
                    var end = data.size
                    var j = start + 1
                    while (j + 2 < data.size) {
                        if (data[j].toInt() == 0 && data[j + 1].toInt() == 0 &&
                            (data[j + 2].toInt() == 1 ||
                                (data[j + 2].toInt() == 0 && j + 3 < data.size && data[j + 3].toInt() == 1))
                        ) {
                            end = j
                            break
                        }
                        j++
                    }
                    val nal = data.copyOfRange(start, end)
                    if (type == 7) sps = nal else pps = nal
                    i = end
                    continue
                }
                i = start + 1
                continue
            }
            i++
        }

        if (!configured) {
            if (sps == null || pps == null) return
            if (width <= 0 || height <= 0) return
            if (!configure()) return
            waitingKeyFrame = true
        }

        // 解码器必须从关键帧开始喂，否则画面会花
        if (waitingKeyFrame) {
            if (!isKey) return
            waitingKeyFrame = false
        }

        feedInput(data)
        drainOutput()
    }

    private fun configure(): Boolean {
        val s = sps ?: return false
        val p = pps ?: return false
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(s))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(p))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, surface, null, 0)
            c.start()
            codec = c
            configured = true
            ptsUs = 0
            true
        } catch (e: Exception) {
            Log.w(TAG, "解码器初始化失败: ${e.message}")
            try { codec?.release() } catch (e2: Exception) { /* 忽略 */ }
            codec = null
            configured = false
            false
        }
    }

    private fun feedInput(data: ByteArray) {
        val c = codec ?: return
        try {
            val inIdx = c.dequeueInputBuffer(10_000)
            if (inIdx < 0) return
            val buf = c.getInputBuffer(inIdx) ?: return
            buf.clear()
            if (buf.capacity() < data.size) {
                Log.w(TAG, "输入缓冲区不足: ${buf.capacity()} < ${data.size}")
                c.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                return
            }
            buf.put(data)
            c.queueInputBuffer(inIdx, 0, data.size, ptsUs, 0)
            ptsUs += 33_333
        } catch (e: Exception) {
            Log.w(TAG, "喂入解码数据失败: ${e.message}")
        }
    }

    private fun drainOutput() {
        val c = codec ?: return
        try {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIdx = c.dequeueOutputBuffer(info, 0)
                if (outIdx >= 0) {
                    c.releaseOutputBuffer(outIdx, true)
                    onFrame()
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    val w = f.getInteger(MediaFormat.KEY_WIDTH)
                    val h = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (w > 0 && h > 0) {
                        width = w
                        height = h
                    }
                } else {
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取解码输出失败: ${e.message}")
        }
    }

    @Synchronized
    fun release() {
        configured = false
        try { codec?.stop() } catch (e: Exception) { /* 忽略 */ }
        try { codec?.release() } catch (e: Exception) { /* 忽略 */ }
        codec = null
        sps = null
        pps = null
        waitingKeyFrame = true
    }
}
