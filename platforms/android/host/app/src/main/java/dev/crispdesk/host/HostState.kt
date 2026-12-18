package dev.crispdesk.host

import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

object HostState {
    const val DEFAULT_PORT = 7450

    @Volatile
    var isStreaming: Boolean = false

    @Volatile
    var clientCount: Int = 0

    @Volatile
    var token: String = generateToken()

    @Volatile
    var resolutionLabel: String = "—"

    @Volatile
    var lastError: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        mainHandler.post {
            for (l in listeners) l()
        }
    }

    fun rotateToken() {
        token = generateToken()
        notifyChanged()
    }

    fun localIpv4Addresses(): List<String> {
        val result = ArrayList<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        result.add(ip)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return result.sortedWith(
            compareBy<String>(
                { !(it.startsWith("192.168.") || it.startsWith("10.")) },
                { it }
            )
        )
    }

    private fun generateToken(): String {
        val rng = SecureRandom()
        return "%06d".format(rng.nextInt(1_000_000))
    }
}
