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
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Zero-copy MediaProjection -> VirtualDisplay -> Hardware MediaCodec H.264 encoder.
 *
 * Uses Baseline/Constrained-Baseline + 0 B-frames + high bitrate (12 Mbps) + partial-frame
 * accumulation + post-scroll IDR settle so scrolling dense text stays sharp with zero ghosting.
 */
class ScreenStreamer(
    private val context: Context,
    private val projection: MediaProjection,
    private val maxLongEdge: Int = 1280,
    private val targetFps: Int = 60,
    private val bitrateBps: Int = 12_000_000,
    private val onMetaChanged: (width: Int, height: Int, fps: Int) -> Unit,
    private val onEncodedFrame: (frameId: Int, timestampUs: Long, keyframe: Boolean, annexB: ByteArray) -> Unit
) {
    companion object {
        private const val TAG = "CrispStreamer"
    }

    private val running = AtomicBoolean(false)
    private val frameSeq = AtomicInteger(1)

    @Volatile
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainThread: Thread? = null
    private var callbackThread: HandlerThread? = null
    private var settleHandler: Handler? = null

    @Volatile
    private var cachedConfigNals: ByteArray? = null

    @Volatile
    private var lastKeyframeReqMs: Long = 0L

    @Volatile
    var encodedWidth: Int = 0
        private set

    @Volatile
    var encodedHeight: Int = 0
        private set

    private val postScrollSettleTask = Runnable {
        if (running.get()) {
            requestKeyframe(force = true)
        }
    }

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
        val cbHandler = Handler(callbackThread!!.looper)
        settleHandler = cbHandler

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }, cbHandler)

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
        // Try progressively simpler format profiles so one unsupported OEM hint never
        // causes us to drop KEY_MAX_B_FRAMES=0 or Baseline profile.
        data class Attempt(
            val label: String,
            val profile: Int?,
            val bitrateMode: Int?,
            val maxBFramesZero: Boolean
        )

        val attempts = listOf(
            Attempt(
                "Baseline+CBR+0B",
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                true
            ),
            Attempt(
                "Baseline+DefaultRC+0B",
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                null,
                true
            ),
            Attempt(
                "DefaultProfile+CBR+0B",
                null,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                true
            ),
            Attempt(
                "DefaultProfile+DefaultRC+0B",
                null,
                null,
                true
            ),
            Attempt(
                "Minimal",
                null,
                null,
                false
            )
        )

        var lastErr: Throwable? = null
        for (a in attempts) {
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                    }
                    if (a.profile != null) {
                        setInteger(MediaFormat.KEY_PROFILE, a.profile)
                        setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                    }
                    if (a.bitrateMode != null) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, a.bitrateMode)
                    }
                    if (a.maxBFramesZero && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    // Repeat static frame after 150ms so screen never freezes on a blurry frame.
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 150_000L)
                }
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Configured ${enc.name} with ${a.label}: ${encW}x${encH}@${targetFps}fps ${bitrateBps / 1_000_000}Mbps")
                return enc
            } catch (t: Throwable) {
                lastErr = t
                Log.w(TAG, "Attempt ${a.label} rejected by ${enc.name}: ${t.message}")
                enc.release()
            }
        }
        throw IllegalStateException("Failed to configure H.264 encoder", lastErr)
    }

    fun requestKeyframe(force: Boolean = false) {
        val enc = codec ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastKeyframeReqMs < 350L) return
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
        settleHandler?.removeCallbacks(postScrollSettleTask)
        settleHandler = null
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
        val partialAccum = ByteArrayOutputStream(65536)
        var partialIsKey = false

        while (running.get()) {
            val index = try {
                enc.dequeueOutputBuffer(info, 10_000L)
            } catch (_: Throwable) {
                break
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.i(TAG, "Encoder output format: ${enc.outputFormat}")
                continue
            }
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
                    val isPartial = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        (info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0

                    if (isConfig) {
                        cachedConfigNals = data
                    } else if (isPartial) {
                        partialAccum.write(data)
                        if (isKey) partialIsKey = true
                    } else {
                        val fullFrame = if (partialAccum.size() > 0) {
                            partialAccum.write(data)
                            val merged = partialAccum.toByteArray()
                            partialAccum.reset()
                            merged
                        } else {
                            data
                        }
                        val frameIsKey = isKey || partialIsKey
                        partialIsKey = false

                        val payload = if (frameIsKey) {
                            val cfg = cachedConfigNals
                            if (cfg != null) {
                                ByteArray(cfg.size + fullFrame.size).also {
                                    System.arraycopy(cfg, 0, it, 0, cfg.size)
                                    System.arraycopy(fullFrame, 0, it, cfg.size, fullFrame.size)
                                }
                            } else {
                                fullFrame
                            }
                        } else {
                            fullFrame
                        }

                        // Schedule a crisp keyframe 240ms after motion bursts settle.
                        if (!frameIsKey && fullFrame.size > 4096) {
                            settleHandler?.let { h ->
                                h.removeCallbacks(postScrollSettleTask)
                                h.postDelayed(postScrollSettleTask, 240L)
                            }
                        }

                        val id = frameSeq.getAndIncrement()
                        onEncodedFrame(id, info.presentationTimeUs, frameIsKey, payload)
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
        val w = ((rawW * scale).toInt() and 15.inv()).coerceAtLeast(16)
        val h = ((rawH * scale).toInt() and 15.inv()).coerceAtLeast(16)
        return w to h
    }
}
