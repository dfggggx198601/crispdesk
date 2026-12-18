package dev.crispdesk.host

import android.content.Context
import android.os.Build
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-dependency HTTP + RFC 6455 WebSocket server embedded in CrispDesk Android Host.
 * Serves the built-in WebCodecs viewer on GET / and streams crisp-proto binary frames on /ws.
 */
class CrispServer(
    private val context: Context,
    private val port: Int,
    private val token: String,
    private val onViewerConnected: () -> Unit,
    private val onClientCountChanged: (Int) -> Unit,
    private val onBinaryMessage: (ByteArray) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = CopyOnWriteArrayList<WsClient>()

    @Volatile
    private var lastMetaJson: String =
        """{"type":"meta","width":720,"height":1280,"fps":60,"device":"${Build.MODEL}","a11y":false}"""

    private val viewerHtmlBytes: ByteArray by lazy {
        context.assets.open("viewer.html").use { it.readBytes() }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("0.0.0.0", port))
        serverSocket = ss
        acceptThread = Thread({ acceptLoop(ss) }, "CrispServerAccept").apply { start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        for (c in clients) c.close()
        clients.clear()
        onClientCountChanged(0)
    }

    fun updateMeta(width: Int, height: Int, fps: Int) {
        val safeModel = Build.MODEL.replace("\"", "")
        val a11y = CrispAccessibilityService.isEnabled()
        lastMetaJson =
            """{"type":"meta","width":$width,"height":$height,"fps":$fps,"device":"$safeModel","a11y":$a11y}"""
        for (c in clients) {
            c.sendText(lastMetaJson)
        }
    }

    fun broadcastVideo(frameBytes: ByteArray, isKeyframe: Boolean) {
        if (clients.isEmpty()) return
        for (c in clients) {
            c.sendVideo(frameBytes, isKeyframe)
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            socket.tcpNoDelay = true
            try {
                socket.sendBufferSize = 256 * 1024
                // DSCP EF (0xB8) maps to WMM Voice/Video high-priority Wi-Fi queue to minimize Beacon jitter.
                socket.trafficClass = 0xB8
            } catch (_: Throwable) {
            }
            Thread({ handleConnection(socket) }, "CrispConn-${socket.port}").start()
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream(), 65536)
            val output = BufferedOutputStream(socket.getOutputStream(), 65536)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val rawTarget = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val path = rawTarget.substringBefore('?')
            val query = rawTarget.substringAfter('?', "")
            val queryToken = parseQueryParam(query, "token")

            if (path == "/ws") {
                if (queryToken != token) {
                    writeHttpError(output, 401, "Unauthorized")
                    socket.close()
                    return
                }
                val wsKey = headers["sec-websocket-key"]
                if (wsKey.isNullOrEmpty()) {
                    writeHttpError(output, 400, "Bad WebSocket Request")
                    socket.close()
                    return
                }
                val accept = computeWsAccept(wsKey)
                val resp = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: $accept\r\n")
                    append("\r\n")
                }
                output.write(resp.toByteArray(Charsets.US_ASCII))
                output.flush()

                socket.soTimeout = 0
                val client = WsClient(socket, socket.getOutputStream(), onViewerConnected)
                clients.add(client)
                onClientCountChanged(clients.size)
                client.sendText(lastMetaJson)
                onViewerConnected()

                try {
                    readWsLoop(DataInputStream(input), client)
                } finally {
                    clients.remove(client)
                    client.close()
                    onClientCountChanged(clients.size)
                }
                return
            }

            if (path == "/" || path == "/index.html") {
                val body = viewerHtmlBytes
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: text/html; charset=utf-8\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }
                output.write(header.toByteArray(Charsets.US_ASCII))
                output.write(body)
                output.flush()
                socket.close()
                return
            }

            if (path == "/api/health") {
                val body = """{"ok":true,"clients":${clients.size},"a11y":${CrispAccessibilityService.isEnabled()}}"""
                    .toByteArray(Charsets.UTF_8)
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }
                output.write(header.toByteArray(Charsets.US_ASCII))
                output.write(body)
                output.flush()
                socket.close()
                return
            }

            writeHttpError(output, 404, "Not Found")
            socket.close()
        } catch (_: Throwable) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readWsLoop(dis: DataInputStream, client: WsClient) {
        while (running.get() && !client.closed.get()) {
            val b0 = try {
                dis.readUnsignedByte()
            } catch (_: IOException) {
                break
            }
            val b1 = dis.readUnsignedByte()
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = dis.readUnsignedShort().toLong()
            } else if (len == 127L) {
                len = dis.readLong()
            }
            if (len < 0 || len > 1_048_576) break

            val maskKey = if (masked) ByteArray(4).also { dis.readFully(it) } else null
            val payload = ByteArray(len.toInt())
            dis.readFully(payload)
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }

            when (opcode) {
                0x2 -> onBinaryMessage(payload) // Binary frame
                0x8 -> break // Close
                0x9 -> client.sendPong(payload) // Ping
                else -> {}
            }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (sb.length < 8192) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(c.toChar())
        }
        return null
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return pair.substring(eq + 1)
            }
        }
        return null
    }

    private fun computeWsAccept(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val hash = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(hash, Base64.NO_WRAP)
    }

    private fun writeHttpError(out: BufferedOutputStream, code: Int, msg: String) {
        val body = msg.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $msg\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private class WsClient(
        private val socket: Socket,
        private val out: java.io.OutputStream,
        private val onKeyframeRequested: () -> Unit
    ) {
        val closed = AtomicBoolean(false)
        private val writeExec: ExecutorService = Executors.newSingleThreadExecutor()
        @Volatile
        private var queuedVideoFrames = 0
        @Volatile
        private var droppingUntilKeyframe = false

        fun sendText(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            writeExec.execute { writeWsFrame(0x1, bytes) }
        }

        fun sendPong(payload: ByteArray) {
            writeExec.execute { writeWsFrame(0xA, payload) }
        }

        fun sendVideo(frameBytes: ByteArray, isKeyframe: Boolean) {
            // Never drop a single middle P-frame and keep sending later P-frames (causes H.264 ghosting).
            // Only shed load on genuine backlog (> 10 frames), then wait cleanly for the next IDR keyframe.
            if (droppingUntilKeyframe) {
                if (!isKeyframe) return
                droppingUntilKeyframe = false
            } else if (!isKeyframe && queuedVideoFrames >= 10) {
                droppingUntilKeyframe = true
                onKeyframeRequested()
                return
            }
            queuedVideoFrames++
            writeExec.execute {
                try {
                    writeWsFrame(0x2, frameBytes)
                } finally {
                    queuedVideoFrames = (queuedVideoFrames - 1).coerceAtLeast(0)
                }
            }
        }

        private fun writeWsFrame(opcode: Int, payload: ByteArray) {
            if (closed.get()) return
            try {
                val len = payload.size
                val hdrLen = when {
                    len <= 125 -> 2
                    len <= 65535 -> 4
                    else -> 10
                }
                val packet = ByteArray(hdrLen + len)
                packet[0] = (0x80 or (opcode and 0x0F)).toByte()
                when {
                    len <= 125 -> packet[1] = len.toByte()
                    len <= 65535 -> {
                        packet[1] = 126
                        packet[2] = ((len ushr 8) and 0xFF).toByte()
                        packet[3] = (len and 0xFF).toByte()
                    }
                    else -> {
                        packet[1] = 127
                        packet[6] = ((len ushr 24) and 0xFF).toByte()
                        packet[7] = ((len ushr 16) and 0xFF).toByte()
                        packet[8] = ((len ushr 8) and 0xFF).toByte()
                        packet[9] = (len and 0xFF).toByte()
                    }
                }
                System.arraycopy(payload, 0, packet, hdrLen, len)
                // Single contiguous write avoids Nagle/fragmentation overhead on Wi-Fi.
                out.write(packet)
            } catch (_: Throwable) {
                close()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            writeExec.shutdownNow()
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }
}
