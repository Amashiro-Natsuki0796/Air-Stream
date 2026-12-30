package io.airstrem.cast

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import io.airstrem.R
import io.airstrem.airplay.RaopSender
import io.airstrem.airplay.AirplayDevice as SenderDevice
import io.airstrem.audio.AudioCapture
import io.airstrem.capture.RootAudioCapture
import io.airstrem.discovery.AirPlayDevice

/** Owns the authenticated receiver session and the MediaProjection capture lifetime. */
class AirPlayCastService : Service() {
    private var projection: MediaProjection? = null
    private var capture: AudioCapture? = null
    private var sender: RaopSender? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopped = false
    private var rootCapture: RootAudioCapture? = null
    private lateinit var outputController: AudioOutputController

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCast(intent)
            ACTION_STOP -> stopCast()
            ACTION_SET_VOLUME -> {
                val activeSender = sender
                if (activeSender != null) activeSender.setVolume(intent.getIntExtra(EXTRA_VOLUME, 25).coerceIn(0, 100).toDouble())
                else stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun startCast(intent: Intent) {
        if (sender != null) return
        stopped = false
        outputController = AudioOutputController(this)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = intent.intentExtra(EXTRA_RESULT_DATA)
        val name = intent.getStringExtra(EXTRA_NAME) ?: return stopCast()
        val host = intent.getStringExtra(EXTRA_HOST) ?: return stopCast()
        val port = intent.getIntExtra(EXTRA_PORT, 7000)
        val mode = intent.getStringExtra(EXTRA_CAPTURE_MODE) ?: MODE_NATIVE
        val delayMs = intent.getIntExtra(EXTRA_DELAY_MS, 1500)
        val receiverVolume = intent.getIntExtra(EXTRA_VOLUME, 25).coerceIn(0, 100)
        val receiver = AirPlayReceiver(name, host, port)

        if (mode == MODE_NATIVE) {
            startForeground(NOTIFICATION_ID, notification("Connecting to ${receiver.name}"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification("Starting root capture for ${receiver.name}"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
        val mediaProjection = if (mode == MODE_NATIVE) {
            if (data == null) return stopCast()
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
                ?: return stopCast()
        } else {
            null
        }
        projection = mediaProjection
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopCast()
        }, Handler(Looper.getMainLooper()))

        val session = RaopSender(
            SenderDevice(receiver.name, receiver.host, receiver.port),
            object : RaopSender.Listener {
                override fun onState(state: RaopSender.State) = Unit
                override fun onLog(message: String) { Log.d(LOG_TAG, message) }
                override fun onStarted() {
                    if (mode == MODE_NATIVE) outputController.mute()
                    updateNotification(if (mode == MODE_ROOT) "Casting privileged system mix to ${receiver.name}" else "Casting to ${receiver.name}; phone audio muted")
                }
                override fun onStopped(reason: String?) {
                    if (!stopped) stopCast()
                }
            }
        )
        sender = session
        session.audioDelayMs = delayMs
        if (mode == MODE_ROOT) {
            rootCapture = RootAudioCapture(
                context = this,
                onPcm = { samples, sampleRate -> session.pushPcm(samples, sampleRate) },
                onError = { message -> reportError(message); stopCast() },
                onLog = { message -> Log.d(LOG_TAG, message) },
            )
        } else {
            capture = AudioCapture(
                mediaProjection ?: return stopCast(),
                onPcm = { samples, sampleRate -> session.pushPcm(samples, sampleRate) },
                onError = { message -> updateNotification(message); stopCast() },
                onLog = { message -> Log.d(LOG_TAG, message) },
            ).also { audio -> audio.onRate = session::onCaptureRate }
        }
        acquireLocks()
        session.start()
        session.setVolume(receiverVolume.toDouble())
        val started = if (mode == MODE_ROOT) rootCapture?.start() == true else capture?.start() == true
        if (!started) stopCast()
    }

    private fun stopCast() {
        if (stopped) return
        stopped = true
        capture?.stop()
        capture = null
        rootCapture?.stop()
        rootCapture = null
        sender?.stop()
        sender = null
        projection = null
        if (::outputController.isInitialized) outputController.restore()
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopCast()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirStrem:cast").apply {
                setReferenceCounted(false)
                acquire(6L * 60L * 60L * 1000L)
            }
        val wifi = getSystemService(WifiManager::class.java)
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "AirStrem:cast").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        runCatching { wifiLock?.release() }
        wifiLock = null
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "AirPlay casting", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_cast)
            .setContentTitle("Air Stream")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun reportError(text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }
        val error = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Air Stream root capture failed")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(ERROR_NOTIFICATION_ID, error)
    }

    private data class AirPlayReceiver(val name: String, val host: String, val port: Int)

    companion object {
        private const val ACTION_START = "io.airstrem.action.START_CAST"
        private const val ACTION_STOP = "io.airstrem.action.STOP_CAST"
        private const val ACTION_SET_VOLUME = "io.airstrem.action.SET_VOLUME"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_NAME = "receiver_name"
        private const val EXTRA_HOST = "receiver_host"
        private const val EXTRA_PORT = "receiver_port"
        private const val EXTRA_CAPTURE_MODE = "capture_mode"
        private const val EXTRA_DELAY_MS = "audio_delay_ms"
        private const val EXTRA_VOLUME = "receiver_volume"
        const val MODE_NATIVE = "native"
        const val MODE_ROOT = "root"
        private const val CHANNEL_ID = "airplay_cast"
        private const val NOTIFICATION_ID = 1002
        private const val ERROR_NOTIFICATION_ID = 1003
        private const val LOG_TAG = "AirStrem"

        fun startIntent(
            context: Context,
            resultCode: Int,
            data: Intent?,
            receiver: AirPlayDevice,
            mode: String,
            delayMs: Int,
            receiverVolume: Int,
        ): Intent =
            Intent(context, AirPlayCastService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_CAPTURE_MODE, mode)
                putExtra(EXTRA_DELAY_MS, delayMs)
                putExtra(EXTRA_VOLUME, receiverVolume.coerceIn(0, 100))
                putExtra(EXTRA_NAME, receiver.name)
                putExtra(EXTRA_HOST, receiver.host.hostAddress)
                putExtra(EXTRA_PORT, receiver.port)
            }

        fun stopIntent(context: Context): Intent = Intent(context, AirPlayCastService::class.java).apply {
            action = ACTION_STOP
        }

        fun volumeIntent(context: Context, receiverVolume: Int): Intent =
            Intent(context, AirPlayCastService::class.java).apply {
                action = ACTION_SET_VOLUME
                putExtra(EXTRA_VOLUME, receiverVolume.coerceIn(0, 100))
            }
    }
}

@Suppress("DEPRECATION")
private fun Intent.intentExtra(key: String): Intent? =
    if (android.os.Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, Intent::class.java)
    else getParcelableExtra(key) as? Intent
