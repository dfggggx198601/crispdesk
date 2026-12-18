package dev.crispdesk.host

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Zero-copy MediaProjection -> VirtualDisplay -> Hardware MediaCodec H.264 encoder.
 * Tuned for ultra-low-latency 60fps streaming (0 B-frames, real-time priority, high operating rate).
 */
class ScreenStreamer(
    private val context: Context,
    private val projection: MediaProjection,
    private val maxLongEdge: Int = 1280,
    private val targetFps: Int = 60,
    private val bitrateBps: Int = 5_000_000,
    private val onMetaChanged: (width: Int, height: Int, fps: Int) -> Unit,
    private val onEncodedFrame: (frameId: Int, timestampUs: Long, keyframe: Boolean, annexB: ByteArray) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val frameSeq = AtomicInteger(1)
    @Volatile
    private var lastKeyframeReqMs: Long = 0L

    @Volatile
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainThread: Thread? = null
    private var callbackThread: HandlerThread? = null

    @Volatile
    private var cachedConfigNals: ByteArray? = null

    @Volatile
    var encodedWidth: Int = 0
        private set

    @Volatile
    var encodedHeight: Int = 0
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val (rawW, rawH, dpi) = currentScreenMetrics()
        val (encW, encH) = fitDimensions(rawW, rawH, maxLongEdge)
        encodedWidth = encW
        encodedHeight = encH

        val enc = configureEncoder(encW, encH)
        val surface = enc.createInputSurface()
        enc.start()

        callbackThread = HandlerThread("CrispProjectionCb").apply { start() }
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }, Handler(callbackThread!!.looper))

        val vd = projection.createVirtualDisplay(
            "CrispDeskCapture",
            encW,
            encH,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        codec = enc
        inputSurface = surface
        virtualDisplay = vd
        onMetaChanged(encW, encH, targetFps)

        drainThread = Thread({ drainLoop(enc) }, "CrispEncoderDrain").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun configureEncoder(encW: Int, encH: Int): MediaCodec {
        val baseFormat = { strictLowLatency: Boolean ->
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                // Avoid periodic 2s keyframe bitrate spikes; keyframes are requested on connect/recovery.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime
                }
                if (strictLowLatency) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
                    }
                }
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L)
            }
        }

        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            enc.configure(baseFormat(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return enc
        } catch (_: Throwable) {
            enc.release()
        }

        // Fallback for strict OEM codecs that reject OPERATING_RATE / LOW_LATENCY hints.
        val fallback = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        fallback.configure(baseFormat(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return fallback
    }

    fun requestKeyframe() {
        val enc = codec ?: return
        val now = System.currentTimeMillis()
        if (now - lastKeyframeReqMs < 400L) return
        lastKeyframeReqMs = now
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            enc.setParameters(params)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        try {
            codec?.signalEndOfInputStream()
        } catch (_: Throwable) {
        }
        try {
            drainThread?.join(1000)
        } catch (_: Throwable) {
        }
        drainThread = null
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
        try {
            callbackThread?.quitSafely()
        } catch (_: Throwable) {
        }
        callbackThread = null
    }

    private fun drainLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val index = try {
                enc.dequeueOutputBuffer(info, 10_000L)
            } catch (_: Throwable) {
                break
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) continue

            try {
                val outBuf = enc.getOutputBuffer(index)
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    val data = ByteArray(info.size)
                    outBuf.get(data)

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                    if (isConfig) {
                        cachedConfigNals = data
                    } else {
                        val payload = if (isKey) {
                            val cfg = cachedConfigNals
                            if (cfg != null) {
                                ByteArray(cfg.size + data.size).also {
                                    System.arraycopy(cfg, 0, it, 0, cfg.size)
                                    System.arraycopy(data, 0, it, cfg.size, data.size)
                                }
                            } else {
                                data
                            }
                        } else {
                            data
                        }
                        val id = frameSeq.getAndIncrement()
                        onEncodedFrame(id, info.presentationTimeUs, isKey, payload)
                    }
                }
            } finally {
                try {
                    enc.releaseOutputBuffer(index, false)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun currentScreenMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            Triple(b.width(), b.height(), dpi)
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    private fun fitDimensions(rawW: Int, rawH: Int, maxLongEdge: Int): Pair<Int, Int> {
        val longEdge = maxOf(rawW, rawH).coerceAtLeast(16)
        val scale = if (longEdge > maxLongEdge) maxLongEdge.toDouble() / longEdge else 1.0
        // Align to 16px macroblocks for maximum hardware MediaCodec compatibility & speed.
        val w = ((rawW * scale).toInt() and 15.inv()).coerceAtLeast(16)
        val h = ((rawH * scale).toInt() and 15.inv()).coerceAtLeast(16)
        return w to h
    }
}
