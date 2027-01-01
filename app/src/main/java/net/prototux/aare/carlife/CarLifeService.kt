package net.prototux.aare.carlife

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.prototux.aare.R
import net.prototux.aare.Settings
import net.prototux.aare.host.CarRuntime
import net.prototux.aare.media.MediaHub
import net.prototux.aare.service.ProjectionService
import net.prototux.aare.ui.MainActivity
import net.prototux.aare.video.ProjectionDisplay
import net.prototux.aare.video.VideoCodecKind
import net.prototux.aare.video.VideoEncoder

/**
 * Foreground service hosting AARE's car UI directly over Baidu CarLife Wi-Fi (Toyota Corolla).
 *
 * Renders AARE once into [VideoEncoder] and sends Annex-B H.264 frames straight to [CarLifeSession],
 * avoiding the extra Android Auto encode/decode hop used when running FT and AARE separately.
 */
class CarLifeService : Service() {
    data class Status(
        val running: Boolean = false,
        val state: CarLifeSession.State = CarLifeSession.State.Idle,
        val label: String = "Stopped",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private val beacon = CarLifeBeacon(scope)
    private var session: CarLifeSession? = null
    private var runtime: CarRuntime? = null
    private var mediaHub: MediaHub? = null
    private var encoder: VideoEncoder? = null
    private var display: ProjectionDisplay? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat("CarLife Wi-Fi: waiting for Corolla")
        if (session == null) startServer()
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        shutdown()
        uiScope.cancel()
        scope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun startForegroundCompat(text: String) {
        val open = PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 11, Intent(this, CarLifeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        ProjectionService.ensureChannel(this)
        val note = ProjectionService.notificationBuilder(this)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("AARE CarLife")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_action_stop), stop)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, note)
        }
    }

    private fun startServer() {
        acquireWakeLock()
        val link = WifiChannelLink(
            ports = mapOf(
                CarLifeProtocol.CH_CMD to PORT_CMD,
                CarLifeProtocol.CH_VIDEO to PORT_VIDEO,
                CarLifeProtocol.CH_MEDIA to PORT_MEDIA,
                CarLifeProtocol.CH_TTS to PORT_TTS,
                CarLifeProtocol.CH_VR to PORT_VR,
                CarLifeProtocol.CH_CTRL to PORT_CTRL,
            ),
            onBound = { port -> CarLifeLog.i("Service", "Listening on TCP $port") },
            onBusy = { port -> CarLifeLog.w("Service", "TCP port $port is already in use") },
        )
        val s = CarLifeSession(this, link, scope, maxFps = 30)
        s.onVideoInit = { w, h, fps -> main.post { startProjection(s, w, h, fps) } }
        s.onVideoStart = { encoder?.setSuspended(false); encoder?.requestKeyFrame() }
        s.onVideoPause = { encoder?.setSuspended(true) }
        s.onNeedKeyframe = { encoder?.requestKeyFrame() }
        s.onTouch = { ev ->
            main.post {
                display?.dispatchTouch(ev)
                ev.recycle()
            }
        }
        s.onBack = { main.post { runtime?.back() } }
        s.onStopVideo = { main.post { teardownProjection() } }
        session = s
        scope.launch {
            s.state.collect { st ->
                val text = when (st) {
                    CarLifeSession.State.Idle -> "CarLife Wi-Fi: waiting for Corolla"
                    is CarLifeSession.State.Linked -> "Corolla connected — negotiating video"
                    is CarLifeSession.State.Negotiated -> "Ready (${st.width}×${st.height} @ ${st.fps} fps)"
                    is CarLifeSession.State.Projecting -> "Projecting (${st.width}×${st.height} @ ${st.fps} fps)"
                }
                _status.value = Status(running = true, state = st, label = text)
            }
        }
        beacon.start()
        s.start()
        _status.value = Status(running = true, state = CarLifeSession.State.Idle, label = "CarLife Wi-Fi: waiting for Corolla")
    }

    private fun startProjection(s: CarLifeSession, width: Int, height: Int, fps: Int) {
        teardownProjection()
        val dpi = DEFAULT_DPI
        val bitrate = VideoEncoder.defaultBitrate(width, height, fps, wireless = true)
        lateinit var enc: VideoEncoder
        enc = VideoEncoder(
            width = width,
            height = height,
            fps = fps,
            kind = VideoCodecKind.H264,
            bitrate = bitrate,
            headroom = CarLifeProtocol.HEAD_STREAM,
            constantBitrate = true,
            iFrameIntervalSec = 2,
            sink = object : VideoEncoder.Sink {
                override fun onCodecConfig(data: ByteArray, offset: Int, length: Int) {
                    s.onCodecConfig(data, offset, length)
                }

                override fun onFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, keyFrame: Boolean) {
                    s.sendVideoFrame(data, offset, length, keyFrame)
                    enc.recycle(data)
                }

                override fun onError(e: Exception) {
                    CarLifeLog.e("Service", "CarLife VideoEncoder error", e)
                }
            },
        )
        enc.start()
        encoder = enc

        val hub = MediaHub(this, uiScope)
        val rt = CarRuntime(this, uiScope, Settings(this), hub, ownsMedia = false, primary = true, phoneScreenAllowed = false)
        rt.densityDpi = dpi
        rt.screenWidthDp = (width * 160) / dpi
        rt.screenHeightDp = (height * 160) / dpi
        rt.exitLabel = "Toyota"
        rt.exitToCar = { scope.launch { s.goToCarHome() } }
        rt.start()
        mediaHub = hub
        runtime = rt

        val pd = ProjectionDisplay(this, width, height, dpi, enc.inputSurface) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                rt.Root(Modifier.fillMaxSize())
            }
        }
        display = pd
        pd.show()
        CarLifeLog.i("Service", "Mounted AARE CarRuntime on CarLife ${width}x$height @ ${dpi}dpi")
    }

    private fun teardownProjection() {
        runCatching { display?.release() }
        display = null
        runCatching { encoder?.stop() }
        encoder = null
        runCatching { runtime?.stop() }
        runtime = null
        runCatching { mediaHub?.release() }
        mediaHub = null
    }

    private fun shutdown() {
        beacon.stop()
        session?.stop()
        session = null
        main.post { teardownProjection() }
        releaseWakeLock()
        _status.value = Status()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aare:carlife")
            ?.apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L)
            }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "net.prototux.aare.carlife.START"
        const val ACTION_STOP = "net.prototux.aare.carlife.STOP"
        private const val NOTIFICATION_ID = 9
        private const val DEFAULT_DPI = 160

        const val PORT_CMD = 7240
        const val PORT_VIDEO = 8240
        const val PORT_MEDIA = 9240
        const val PORT_TTS = 9241
        const val PORT_VR = 9242
        const val PORT_CTRL = 9340

        private val _status = MutableStateFlow(Status())
        val status: StateFlow<Status> = _status

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CarLifeService::class.java).setAction(ACTION_START),
            )
        }

        @Volatile private var instance: CarLifeService? = null

        fun goToCarHome(): Boolean {
            val svc = instance ?: return false
            val s = svc.session ?: return false
            svc.scope.launch { s.goToCarHome() }
            return true
        }

        fun stop(context: Context) {
            context.startService(Intent(context, CarLifeService::class.java).setAction(ACTION_STOP))
        }
    }
}
