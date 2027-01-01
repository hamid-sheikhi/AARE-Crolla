package net.prototux.aare.carlife

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Self-contained Baidu CarLife session over [CarLifeLink] tailored for Toyota Corolla head units.
 *
 * Implements the verified Corolla handshake (protocol version match, foreground, screen state,
 * device info, module status, statistics/feature config, optional RSA/AES encryption, data
 * subscribe, Bluetooth pair reply, video negotiation) and forwards Annex-B H.264 frames directly
 * from AARE's VideoEncoder alongside decoded touch MotionEvents.
 */
class CarLifeSession(
    private val context: Context,
    private val link: CarLifeLink,
    private val scope: CoroutineScope,
    private val maxFps: Int = 30,
    private val deviceName: String = Build.MODEL.orEmpty().ifBlank { "AARE" },
) {
    sealed class State {
        data object Idle : State()
        data class Linked(val via: String) : State()
        data class Negotiated(val via: String, val width: Int, val height: Int, val fps: Int) : State()
        data class Projecting(val via: String, val width: Int, val height: Int, val fps: Int) : State()
    }

    private val tag = "Session"
    private val crypto = CarLifeCrypto()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    var onVideoInit: ((width: Int, height: Int, fps: Int) -> Unit)? = null
    var onVideoStart: (() -> Unit)? = null
    var onVideoPause: (() -> Unit)? = null
    var onNeedKeyframe: (() -> Unit)? = null
    var onTouch: ((MotionEvent) -> Unit)? = null
    var onBack: (() -> Unit)? = null
    var onStopVideo: (() -> Unit)? = null

    @Volatile private var matched = false
    @Volatile private var projecting = false
    @Volatile private var videoReady = false
    @Volatile private var width = 1280
    @Volatile private var height = 720
    @Volatile private var fps = 30
    @Volatile private var codecConfig: ByteArray? = null
    @Volatile private var sentConfig = false
    @Volatile private var lastDownTime = 0L

    private var heartbeatJob: Job? = null
    private var lastVideoSendMs = 0L

    fun start() {
        link.start(
            scope = scope,
            onMessage = { channel, head, body -> onMessage(channel, head, body) },
            onEvent = { msg -> CarLifeLog.i(tag, msg) },
            onConnected = {
                CarLifeLog.i(tag, "Head unit connected on ${link.name}")
                _state.value = State.Linked(link.name)
            },
            onClosed = { reason ->
                CarLifeLog.i(tag, "CarLife link closed: $reason")
                reset()
            },
        )
    }

    /** Asks the Toyota Corolla head unit to return to its native home screen while keeping CarLife connected. */
    fun goToCarHome(): Boolean {
        if (!matched || !cmd(CarLifeProtocol.CMD_GO_TO_DESKTOP)) return false
        CarLifeLog.i(tag, "Requested head unit to return to native home screen while keeping CarLife connected")
        return true
    }

    fun stop() {
        runCatching { link.stop() }
        reset()
    }

    private fun reset() {
        matched = false
        projecting = false
        videoReady = false
        sentConfig = false
        codecConfig = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        crypto.reset()
        onStopVideo?.invoke()
        _state.value = State.Idle
    }

    fun onCodecConfig(data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        codecConfig = data.copyOfRange(offset, offset + length)
        sentConfig = false
    }

    fun sendVideoFrame(data: ByteArray, offset: Int, length: Int, keyFrame: Boolean) {
        if (!projecting || !videoReady || !link.connected || length <= 0) return
        val cfg = codecConfig
        if (cfg != null && (keyFrame || !sentConfig)) {
            sendVideoPayload(cfg)
            sentConfig = true
        }
        val ts = videoClock()
        if (!crypto.active && offset == CarLifeProtocol.HEAD_STREAM && length == data.size - offset) {
            CarLifeFraming.putStreamHeader(data, CarLifeProtocol.VIDEO_DATA, ts)
            if (link.send(CarLifeProtocol.CH_VIDEO, data)) lastVideoSendMs = SystemClock.elapsedRealtime()
        } else {
            val payload = data.copyOfRange(offset, offset + length)
            sendVideoPayload(payload, ts)
        }
    }

    private fun sendVideoPayload(payload: ByteArray, ts: Int = videoClock()) {
        val body = if (crypto.active) crypto.encryptOut(payload) else payload
        val packet = CarLifeFraming.stream(CarLifeProtocol.VIDEO_DATA, body, ts)
        if (link.send(CarLifeProtocol.CH_VIDEO, packet)) lastVideoSendMs = SystemClock.elapsedRealtime()
    }

    private fun videoClock(): Int = (System.currentTimeMillis() / 1000L).toInt()

    private fun cmd(serviceId: Int, payload: ByteArray = ByteArray(0)): Boolean {
        val body = if (crypto.active && payload.isNotEmpty()) crypto.encryptOut(payload) else payload
        return link.send(CarLifeProtocol.CH_CMD, CarLifeFraming.cmd(serviceId, body))
    }

    private fun onMessage(channel: Int, head: ByteArray, rawBody: ByteArray) {
        val body = if (channel == CarLifeProtocol.CH_CMD && rawBody.isNotEmpty()) {
            crypto.decryptIn(rawBody)
        } else {
            rawBody
        }
        when (channel) {
            CarLifeProtocol.CH_CMD -> handleCmd(CarLifeFraming.parseCmd(head, body))
            CarLifeProtocol.CH_CTRL -> handleCtrl(CarLifeFraming.parseCmd(head, body))
            else -> Unit
        }
    }

    private fun handleCmd(c: CarLifeFraming.Cmd) {
        when (c.serviceId) {
            CarLifeProtocol.CMD_HU_PROTOCOL_VERSION -> onProtocolVersion(ProtoReader(c.payload))
            CarLifeProtocol.CMD_HU_INFO -> {
                val r = ProtoReader(c.payload)
                CarLifeLog.i(tag, "Head unit info: brand=${r.string(13).orEmpty()} model=${r.string(4).orEmpty()}")
            }
            CarLifeProtocol.CMD_STATISTIC_INFO -> {
                cmd(CarLifeProtocol.CMD_MD_AUTHEN_RESULT, ProtoWriter().bool(1, true).toByteArray())
                cmd(CarLifeProtocol.CMD_MD_FEATURE_CONFIG_REQUEST)
            }
            CarLifeProtocol.CMD_HU_FEATURE_CONFIG_RESPONSE -> {
                val features = ProtoReader(c.payload).messages(2).associate { (it.string(1) ?: "") to it.int(2) }
                if (features["CONTENT_ENCRYPTION"] == 1) {
                    CarLifeLog.i(tag, "Head unit requested content encryption; asking for RSA public key")
                    cmd(CarLifeProtocol.CMD_MD_RSA_PUBLIC_KEY_REQUEST)
                } else {
                    CarLifeLog.i(tag, "Continuing CarLife link in plaintext")
                }
            }
            CarLifeProtocol.CMD_HU_RSA_PUBLIC_KEY_RESPONSE -> {
                if (crypto.active) return
                val pub = ProtoReader(c.payload).string(1) ?: ""
                val req = crypto.aesKeyRequest(pub)
                if (req == null) {
                    CarLifeLog.w(tag, "RSA public key unusable; staying in plaintext")
                } else {
                    crypto.armIncoming()
                    if (!cmd(CarLifeProtocol.CMD_MD_AES_KEY_SEND_REQUEST, ProtoWriter().string(1, req).toByteArray())) {
                        crypto.reset()
                    }
                }
            }
            CarLifeProtocol.CMD_HU_AES_REC_RESPONSE -> {
                if (crypto.enableOutgoing()) {
                    cmd(CarLifeProtocol.CMD_MD_ENCRYPT_READY)
                    CarLifeLog.i(tag, "AES content encryption enabled")
                }
            }
            CarLifeProtocol.CMD_HU_AUTHEN_REQUEST -> {
                val random = ProtoReader(c.payload).string(1) ?: ""
                val answer = if (CarLifeAuth.isV2(random)) {
                    CarLifeAuth.answer(random, Build.BRAND.orEmpty(), Build.MODEL.orEmpty(), Build.VERSION.SDK_INT.toString())
                } else null
                cmd(CarLifeProtocol.CMD_MD_AUTHEN_RESPONSE, ProtoWriter().string(1, answer ?: random).toByteArray())
            }
            CarLifeProtocol.CMD_HU_AUTHEN_RESULT -> {
                if (ProtoReader(c.payload).bool(1)) {
                    cmd(CarLifeProtocol.CMD_MD_AUTHEN_RESULT, ProtoWriter().bool(1, true).toByteArray())
                }
            }
            CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE -> {
                cmd(CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE_DONE, subscribeDone(c.payload))
            }
            CarLifeProtocol.CMD_HU_BT_PAIR_INFO -> {
                cmd(CarLifeProtocol.CMD_MD_BT_PAIR_INFO, btPairInfo(1))
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_INIT -> onVideoInitRequest(ProtoReader(c.payload))
            CarLifeProtocol.CMD_VIDEO_ENCODER_START -> startProjection()
            CarLifeProtocol.CMD_VEHICLE_FOREGROUND -> {
                if (videoReady && !projecting) startProjection()
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_PAUSE -> {
                projecting = false
                heartbeatJob?.cancel()
                heartbeatJob = null
                onVideoPause?.invoke()
                if (videoReady) _state.value = State.Negotiated(link.name, width, height, fps)
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_RESET -> {
                sentConfig = false
                onNeedKeyframe?.invoke()
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE -> {
                val asked = ProtoReader(c.payload).int(1, fps)
                cmd(CarLifeProtocol.CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE, ProtoWriter().int32(1, asked).toByteArray())
            }
            CarLifeProtocol.CMD_GO_TO_FOREGROUND -> {
                cmd(CarLifeProtocol.CMD_GO_TO_FOREGROUND_RESPONSE)
                if (videoReady && !projecting) startProjection()
            }
            else -> Unit
        }
    }

    private fun onProtocolVersion(r: ProtoReader) {
        val major = r.int(1)
        val minor = r.int(2)
        if (matched) return
        CarLifeLog.i(tag, "Matched CarLife protocol version $major.$minor")
        cmd(CarLifeProtocol.CMD_PROTOCOL_VERSION_MATCH_STATUS, ProtoWriter().int32(1, 1).toByteArray())
        matched = true
        cmd(CarLifeProtocol.CMD_FOREGROUND)
        val pm = context.getSystemService(PowerManager::class.java)
        cmd(if (pm?.isInteractive != false) CarLifeProtocol.CMD_SCREEN_ON else CarLifeProtocol.CMD_SCREEN_OFF)
        cmd(CarLifeProtocol.CMD_MD_INFO, deviceInfo())
        scope.launch {
            delay(500)
            if (matched) cmd(CarLifeProtocol.CMD_MODULE_STATUS, moduleStatus())
        }
    }

    private fun onVideoInitRequest(r: ProtoReader) {
        val carW = r.int(1, 1280).coerceIn(320, 2560)
        val carH = r.int(2, 720).coerceIn(240, 1440)
        val askedFps = r.int(3, maxFps)
        width = carW and 1.inv()
        height = carH and 1.inv()
        fps = if (askedFps in 1..maxFps) askedFps else maxFps
        videoReady = true
        sentConfig = false
        CarLifeLog.i(tag, "Video negotiated: ${width}x$height @ $fps fps (requested=$askedFps)")
        onVideoInit?.invoke(width, height, fps)
        cmd(
            CarLifeProtocol.CMD_VIDEO_ENCODER_INIT_DONE,
            ProtoWriter().int32(1, width).int32(2, height).int32(3, if (askedFps > 0) askedFps else fps).toByteArray(),
        )
        cmd(CarLifeProtocol.CMD_FOREGROUND)
        _state.value = State.Negotiated(link.name, width, height, fps)
    }

    private fun startProjection() {
        if (!videoReady) return
        projecting = true
        sentConfig = false
        _state.value = State.Projecting(link.name, width, height, fps)
        onVideoStart?.invoke()
        onNeedKeyframe?.invoke()
        startHeartbeat()
        CarLifeLog.i(tag, "Projection started: ${width}x$height @ $fps fps")
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && projecting) {
                delay(500)
                if (SystemClock.elapsedRealtime() - lastVideoSendMs >= 900L) {
                    val empty = CarLifeFraming.stream(CarLifeProtocol.VIDEO_HEARTBEAT, ByteArray(0), videoClock())
                    link.send(CarLifeProtocol.CH_VIDEO, empty)
                }
            }
        }
    }

    private fun handleCtrl(c: CarLifeFraming.Cmd) {
        when (c.serviceId) {
            CarLifeProtocol.TOUCH_ACTION -> {
                val r = ProtoReader(c.payload)
                val raw = r.int(1, -1)
                val x = r.int(2, -1)
                val y = r.int(3, -1)
                if (raw >= 0 && x >= 0 && y >= 0) dispatchMotion(raw and 0xFF, x, y)
            }
            CarLifeProtocol.TOUCH_DOWN -> point(c.payload) { x, y -> dispatchMotion(MotionEvent.ACTION_DOWN, x, y) }
            CarLifeProtocol.TOUCH_MOVE -> point(c.payload) { x, y -> dispatchMotion(MotionEvent.ACTION_MOVE, x, y) }
            CarLifeProtocol.TOUCH_UP -> point(c.payload) { x, y -> dispatchMotion(MotionEvent.ACTION_UP, x, y) }
            CarLifeProtocol.TOUCH_SINGLE_CLICK -> point(c.payload) { x, y ->
                dispatchMotion(MotionEvent.ACTION_DOWN, x, y)
                dispatchMotion(MotionEvent.ACTION_UP, x, y)
            }
            CarLifeProtocol.TOUCH_DOUBLE_CLICK -> point(c.payload) { x, y ->
                dispatchMotion(MotionEvent.ACTION_DOWN, x, y)
                dispatchMotion(MotionEvent.ACTION_UP, x, y)
                scope.launch {
                    delay(60)
                    dispatchMotion(MotionEvent.ACTION_DOWN, x, y)
                    dispatchMotion(MotionEvent.ACTION_UP, x, y)
                }
            }
            CarLifeProtocol.TOUCH_LONG_PRESS -> point(c.payload) { x, y ->
                dispatchMotion(MotionEvent.ACTION_DOWN, x, y)
                scope.launch {
                    delay(800)
                    dispatchMotion(MotionEvent.ACTION_UP, x, y)
                }
            }
            CarLifeProtocol.CAR_HARD_KEY_CODE -> {
                val key = ProtoReader(c.payload).int(1, -1)
                if (key == 4 || key == 0x04) onBack?.invoke()
            }
            else -> Unit
        }
    }

    private fun dispatchMotion(action: Int, rawX: Int, rawY: Int) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN || lastDownTime == 0L) lastDownTime = now
        val x = rawX.toFloat().coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        val y = rawY.toFloat().coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
        val ev = MotionEvent.obtain(lastDownTime, now, action, x, y, 0)
        onTouch?.invoke(ev)
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) lastDownTime = 0L
    }

    private inline fun point(payload: ByteArray, use: (Int, Int) -> Unit) {
        val r = ProtoReader(payload)
        val x = r.int(1, -1)
        val y = r.int(2, -1)
        if (x >= 0 && y >= 0) use(x, y)
    }

    private fun subscribeDone(payload: ByteArray): ByteArray {
        val modules = ProtoReader(payload).messages(2).map { it.int(1, 0) }
        val w = ProtoWriter().int32(1, modules.size)
        for (id in modules) w.message(2, ProtoWriter().int32(1, id).bool(2, id == 0 || id == 2))
        return w.toByteArray()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun btPairInfo(status: Int): ByteArray {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val address = try {
            if (context.checkSelfPermission("android.permission.LOCAL_MAC_ADDRESS") == PackageManager.PERMISSION_GRANTED) {
                adapter?.address.orEmpty()
            } else ""
        } catch (_: SecurityException) { "" }
        val name = try { adapter?.name.orEmpty() } catch (_: SecurityException) { "" }.ifBlank { deviceName }
        return ProtoWriter()
            .string(1, address)
            .string(2, "")
            .string(5, "00001101-0000-1000-8000-00805F9B34FB")
            .string(6, name)
            .int32(7, status)
            .toByteArray()
    }

    private fun deviceInfo(): ByteArray {
        val abis = Build.SUPPORTED_ABIS
        val abi1 = abis.getOrNull(0) ?: "arm64-v8a"
        val abi2 = abis.getOrNull(1) ?: abi1
        val cid = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull() ?: "aare"
        return ProtoWriter()
            .string(1, "Android")
            .string(2, Build.BOARD)
            .string(3, Build.BOOTLOADER)
            .string(4, Build.BRAND)
            .string(5, abi1)
            .string(6, abi2)
            .string(7, Build.DEVICE)
            .string(8, Build.DISPLAY)
            .string(9, Build.FINGERPRINT)
            .string(10, Build.HARDWARE)
            .string(11, Build.HOST)
            .string(12, cid)
            .string(13, Build.MANUFACTURER)
            .string(14, Build.MODEL)
            .string(15, Build.PRODUCT)
            .string(16, "unknown")
            .string(17, Build.VERSION.CODENAME)
            .string(18, Build.VERSION.INCREMENTAL)
            .string(19, Build.VERSION.RELEASE)
            .string(20, Build.VERSION.SDK_INT.toString())
            .int32(21, Build.VERSION.SDK_INT)
            .string(22, deviceName)
            .toByteArray()
    }

    private fun moduleStatus(): ByteArray {
        val modules = listOf(
            CarLifeProtocol.MODULE_PHONE to 0,
            CarLifeProtocol.MODULE_NAVI to 1,
            CarLifeProtocol.MODULE_MUSIC to 1,
            CarLifeProtocol.MODULE_VR to 0,
            CarLifeProtocol.MODULE_MIC to 0,
        )
        val w = ProtoWriter().int32(1, modules.size)
        for ((id, st) in modules) w.message(2, ProtoWriter().int32(1, id).int32(2, st))
        return w.toByteArray()
    }
}
