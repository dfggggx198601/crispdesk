package dev.crispdesk.host

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service owning MediaProjection, hardware encoder, and CrispServer.
 */
class ScreenShareService : Service() {

    companion object {
        const val ACTION_START = "dev.crispdesk.host.action.START"
        const val ACTION_STOP = "dev.crispdesk.host.action.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "crispdesk_host"
        private const val NOTIF_ID = 1001
    }

    private var projection: MediaProjection? = null
    private var streamer: ScreenStreamer? = null
    private var server: CrispServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAll()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    HostState.lastError = "Screen capture permission denied"
                    HostState.notifyChanged()
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat()
                startPipeline(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "CrispDesk Screen Sharing",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = Intent(this, ScreenShareService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notif = builder
            .setContentTitle("CrispDesk Host Running")
            .setContentText("Port ${HostState.DEFAULT_PORT} · Code ${HostState.token}")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pi)
            .addAction(
                Notification.Action.Builder(null, "Stop", stopPi).build()
            )
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun acquirePerformanceLocks() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "CrispDesk:LowLatencyWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CrispDesk:StreamWake").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releasePerformanceLocks() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wifiLock = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun startPipeline(resultCode: Int, resultData: Intent) {
        stopAll()
        acquirePerformanceLocks()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, resultData)
            projection = mp

            val srv = CrispServer(
                context = applicationContext,
                port = HostState.DEFAULT_PORT,
                token = HostState.token,
                onViewerConnected = { streamer?.requestKeyframe() },
                onClientCountChanged = { count ->
                    HostState.clientCount = count
                    HostState.notifyChanged()
                },
                onBinaryMessage = { bytes -> dispatchRemoteInput(bytes) }
            )
            srv.start()
            server = srv

            val st = ScreenStreamer(
                context = applicationContext,
                projection = mp,
                onMetaChanged = { w, h, fps ->
                    HostState.resolutionLabel = "${w}x${h}@${fps}fps"
                    srv.updateMeta(w, h, fps)
                    HostState.notifyChanged()
                },
                onEncodedFrame = { frameId, tsUs, isKey, annexB ->
                    val packet = CrispProtocol.buildVideoFrame(
                        frameId = frameId,
                        timestampUs = tsUs,
                        codec = CrispProtocol.CODEC_H264,
                        keyframe = isKey,
                        payload = annexB
                    )
                    srv.broadcastVideo(packet, isKey)
                }
            )
            st.start()
            streamer = st

            HostState.isStreaming = true
            HostState.lastError = null
            HostState.notifyChanged()
        } catch (t: Throwable) {
            HostState.lastError = t.message ?: t.javaClass.simpleName
            stopAll()
            HostState.notifyChanged()
            stopSelf()
        }
    }

    private fun dispatchRemoteInput(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val a11y = CrispAccessibilityService.instance
        when (bytes[0]) {
            CrispProtocol.TAG_TOUCH -> {
                val ev = CrispProtocol.parseTouch(bytes) ?: return
                a11y?.handleTouch(ev)
            }

            CrispProtocol.TAG_WHEEL -> {
                val ev = CrispProtocol.parseWheel(bytes) ?: return
                a11y?.handleWheel(ev)
            }

            CrispProtocol.TAG_ANDROID_NAV -> {
                val nav = CrispProtocol.parseNav(bytes) ?: return
                if (nav == CrispProtocol.NAV_REQUEST_KEYFRAME) {
                    streamer?.requestKeyframe()
                } else {
                    a11y?.handleNav(nav)
                }
            }

            CrispProtocol.TAG_TEXT_INPUT -> {
                val text = CrispProtocol.parseText(bytes) ?: return
                a11y?.handleTextInput(text)
            }
        }
    }

    private fun stopAll() {
        streamer?.stop()
        streamer = null
        server?.stop()
        server = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        projection = null
        releasePerformanceLocks()
        HostState.isStreaming = false
        HostState.clientCount = 0
        HostState.resolutionLabel = "—"
        HostState.notifyChanged()
    }
}
