package net.prototux.aare.carlife

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Announces this phone to Toyota Corolla head units over Wi-Fi/hotspot using the same
 * UDP discovery ports as FT:
 * - Periodically broadcasts `"CarlifeHost"` to UDP [CarLifeProtocol.DISCOVERY_PORT] (7999).
 * - Listens on UDP [HELLO_PORT] (8999) and answers `"carlifehost"` probes with a ready reply.
 */
class CarLifeBeacon(private val scope: CoroutineScope) {
    private val tag = "Beacon"
    private var beaconJob: Job? = null
    private var discoveryJob: Job? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    private var sent = 0

    fun start() {
        startBroadcast()
        startResponder()
    }

    fun stop() {
        beaconJob?.cancel()
        beaconJob = null
        runCatching { discoverySocket?.close() }
        discoverySocket = null
        discoveryJob?.cancel()
        discoveryJob = null
    }

    private fun startBroadcast() {
        if (beaconJob?.isActive == true) return
        sent = 0
        beaconJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                sendTick()
                delay(1500)
            }
        }
    }

    private fun sendTick() {
        val targets = NetUtil.broadcastAddresses { true }
        var ok = 0
        if (targets.isNotEmpty()) {
            runCatching {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    for (t in targets) {
                        runCatching {
                            s.send(DatagramPacket(HOST_BYTES, HOST_BYTES.size, t, CarLifeProtocol.DISCOVERY_PORT))
                            ok++
                        }
                    }
                }
            }.onFailure { e ->
                if (sent == 0) CarLifeLog.w(tag, "UDP beacon socket error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        sent++
        if (sent == 1 || sent == 4 || sent % 40 == 0) {
            val list = targets.joinToString(",") { it.hostAddress ?: "?" }.ifBlank { "none" }
            CarLifeLog.i(tag, "Beacon tick=$sent port=${CarLifeProtocol.DISCOVERY_PORT} sent=$ok targets=$list")
        }
    }

    private fun startResponder() {
        if (discoveryJob?.isActive == true) return
        discoveryJob = scope.launch(Dispatchers.IO) {
            val s = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(HELLO_PORT))
                }
            }.getOrElse { e ->
                CarLifeLog.w(tag, "Could not bind UDP $HELLO_PORT: ${e.message ?: e.javaClass.simpleName}")
                return@launch
            }
            discoverySocket = s
            val buf = ByteArray(1024)
            var lastLogMs = 0L
            while (isActive) {
                val p = DatagramPacket(buf, buf.size)
                if (runCatching { s.receive(p) }.isFailure) break
                val text = String(p.data, p.offset, p.length, Charsets.UTF_8)
                if (!text.contains("carlifehost", ignoreCase = true)) continue
                val from = p.address
                if (NetUtil.interfaceFor(from) == null) continue
                runCatching {
                    s.send(DatagramPacket(READY_BYTES, READY_BYTES.size, from, p.port))
                }.onSuccess {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLogMs > 10_000L) {
                        lastLogMs = now
                        CarLifeLog.i(tag, "Replied ready to CarLife probe from ${from.hostAddress}:${p.port}")
                    }
                }
            }
            runCatching { s.close() }
        }
    }

    companion object {
        const val HELLO_PORT = 8999
        private val HOST_BYTES = "CarlifeHost".toByteArray()
        private val READY_BYTES = "{\"carlifehost\":\"carlife\",\"status\":\"ready\"}".toByteArray()
    }
}
