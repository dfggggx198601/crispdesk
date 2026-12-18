package dev.crispdesk.host

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Binary wire codec matching `core/crisp-proto/src/lib.rs` byte-for-byte.
 */
object CrispProtocol {
    const val TAG_WHEEL: Byte = 0x04
    const val TAG_TOUCH: Byte = 0x07
    const val TAG_ANDROID_NAV: Byte = 0x08
    const val TAG_TEXT_INPUT: Byte = 0x09
    const val TAG_VIDEO_CHUNK: Byte = 0x10

    const val CODEC_H264: Byte = 1
    const val CODEC_HEVC: Byte = 2

    const val CHROMA_420: Byte = 1

    const val VIDEO_FLAG_KEYFRAME: Byte = 0x01
    const val VIDEO_FLAG_END_OF_FRAME: Byte = 0x02

    const val TOUCH_DOWN = 0
    const val TOUCH_MOVE = 1
    const val TOUCH_UP = 2
    const val TOUCH_CANCEL = 3

    const val NAV_BACK = 1
    const val NAV_HOME = 2
    const val NAV_RECENTS = 3
    const val NAV_NOTIFICATIONS = 4
    const val NAV_QUICK_SETTINGS = 5
    const val NAV_POWER_DIALOG = 6
    const val NAV_LOCK_SCREEN = 7
    const val NAV_SCREENSHOT = 8
    const val NAV_REQUEST_KEYFRAME = 9

    const val VIDEO_HEADER_SIZE = 20

    fun buildVideoFrame(
        frameId: Int,
        timestampUs: Long,
        codec: Byte,
        keyframe: Boolean,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size
    ): ByteArray {
        val out = ByteArray(VIDEO_HEADER_SIZE + payloadLength)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(TAG_VIDEO_CHUNK)
        bb.put(codec)
        bb.put(CHROMA_420)
        var flags = VIDEO_FLAG_END_OF_FRAME.toInt()
        if (keyframe) flags = flags or VIDEO_FLAG_KEYFRAME.toInt()
        bb.put(flags.toByte())
        bb.putInt(frameId)
        bb.putShort(0) // chunk_index
        bb.putShort(1) // chunk_count
        bb.putLong(timestampUs)
        System.arraycopy(payload, payloadOffset, out, VIDEO_HEADER_SIZE, payloadLength)
        return out
    }

    data class TouchEvent(
        val action: Int,
        val pointerId: Int,
        val normX: Float,
        val normY: Float,
        val seq: Int
    )

    fun parseTouch(bytes: ByteArray): TouchEvent? {
        if (bytes.size < 11 || bytes[0] != TAG_TOUCH) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.get() // tag
        val action = bb.get().toInt() and 0xFF
        val pointerId = bb.get().toInt() and 0xFF
        val xRaw = bb.short.toInt() and 0xFFFF
        val yRaw = bb.short.toInt() and 0xFFFF
        val seq = bb.int
        return TouchEvent(
            action = action,
            pointerId = pointerId,
            normX = (xRaw / 65535.0f).coerceIn(0f, 1f),
            normY = (yRaw / 65535.0f).coerceIn(0f, 1f),
            seq = seq
        )
    }

    fun parseNav(bytes: ByteArray): Int? {
        if (bytes.size < 2 || bytes[0] != TAG_ANDROID_NAV) return null
        return bytes[1].toInt() and 0xFF
    }

    fun parseText(bytes: ByteArray): String? {
        if (bytes.size < 3 || bytes[0] != TAG_TEXT_INPUT) return null
        val len = ((bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8))
        if (bytes.size < 3 + len) return null
        return String(bytes, 3, len, Charsets.UTF_8)
    }

    data class WheelEvent(val normX: Float, val normY: Float, val dx: Float, val dy: Float)

    fun parseWheel(bytes: ByteArray): WheelEvent? {
        if (bytes.size < 15 || bytes[0] != TAG_WHEEL) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.get() // tag
        bb.get() // modifiers
        bb.get() // flags
        val xRaw = bb.short.toInt() and 0xFFFF
        val yRaw = bb.short.toInt() and 0xFFFF
        val dx = bb.float
        val dy = bb.float
        if (!dx.isFinite() || !dy.isFinite()) return null
        return WheelEvent(
            normX = (xRaw / 65535.0f).coerceIn(0f, 1f),
            normY = (yRaw / 65535.0f).coerceIn(0f, 1f),
            dx = dx,
            dy = dy
        )
    }
}
