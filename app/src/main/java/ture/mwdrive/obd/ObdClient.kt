package ture.mwdrive.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import ture.mwdrive.CarData
import ture.mwdrive.DriveState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Talks to an OBDLink MX (STN chip, ELM327 command set) over Bluetooth Classic SPP.
 * Polls speed (010D), RPM (010C) and throttle (0111) and publishes them to [DriveState.car].
 * Reconnects every few seconds until stopped. Close the OBDLink app first: SPP allows one client.
 */
class ObdClient(private val ctx: Context) {
    private var job: Job? = null
    @Volatile private var socket: BluetoothSocket? = null

    fun start(scope: CoroutineScope, address: String) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    session(address)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status("Disconnected: ${e.message ?: e.javaClass.simpleName}")
                }
                DriveState.car.value = DriveState.car.value.copy(connected = false)
                delay(5000)
            }
        }
    }

    fun stop() {
        job?.cancel(); job = null
        runCatching { socket?.close() }; socket = null
        DriveState.car.value = CarData()
        status("Off")
    }

    @SuppressLint("MissingPermission")
    private suspend fun session(address: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) { status("Bluetooth permission missing (open the app)"); return }
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) { status("No Bluetooth on this device"); return }
        if (!adapter.isEnabled) { status("Bluetooth is off"); return }

        status("Connecting…")
        val s = adapter.getRemoteDevice(address).createRfcommSocketToServiceRecord(SPP)
        socket = s
        s.connect()
        s.use { sock ->
            val elm = Elm(sock.inputStream, sock.outputStream)
            elm.cmd("ATZ", 5000)
            for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")) elm.cmd(c)
            status("Looking for the car (ignition on?)…")
            val r = elm.cmd("0100", 15000)
            if (!r.replace(" ", "").contains("4100")) throw IOException("car not answering: ${r.trim().take(40)}")
            // CAN cars answer several PIDs in one request: ~3x the update rate of asking one by one.
            var multi = runCatching { parseMulti(elm.cmd(MULTI)) }.getOrNull()?.let { 0x0D in it && 0x0C in it } == true
            status(if (multi) "Connected (fast mode)" else "Connected")

            var speed = 0f; var rpm = 0f; var throttle = 0f
            var misses = 0
            while (currentCoroutineContext().isActive) {
                var got = false
                if (multi) {
                    val m = parseMulti(elm.cmd(MULTI))
                    if (m != null && 0x0D in m) {
                        speed = m.getValue(0x0D)[0].toFloat(); got = true; misses = 0
                        m[0x0C]?.let { rpm = (it[0] * 256 + it[1]) / 4f }
                        m[0x11]?.let { throttle = it[0] * 100f / 255f }
                    } else if (++misses > 3) { multi = false; status("Connected") }
                } else {
                    parse(elm.cmd("010D"), "0D")?.let { speed = it[0].toFloat(); got = true }
                    parse(elm.cmd("010C"), "0C")?.takeIf { it.size >= 2 }?.let { rpm = (it[0] * 256 + it[1]) / 4f }
                    parse(elm.cmd("0111"), "11")?.let { throttle = it[0] * 100f / 255f }
                }
                if (got) DriveState.car.value = CarData(true, speed, rpm, throttle, SystemClock.elapsedRealtime())
            }
        }
    }

    private fun status(s: String) { DriveState.obdStatus.value = s }

    private class Elm(private val ins: InputStream, private val out: OutputStream) {
        fun cmd(c: String, timeoutMs: Long = 2000): String {
            while (ins.available() > 0) ins.read()
            out.write("$c\r".toByteArray()); out.flush()
            val sb = StringBuilder()
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                if (ins.available() > 0) {
                    val b = ins.read()
                    if (b < 0) throw IOException("adapter closed the connection")
                    if (b == '>'.code) return sb.toString()
                    sb.append(b.toChar())
                } else {
                    if (SystemClock.elapsedRealtime() > deadline) throw IOException("timeout on $c")
                    Thread.sleep(4)
                }
            }
        }
    }

    companion object {
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val MULTI = "010D0C11"
        private val PID_LEN = mapOf(0x0D to 1, 0x0C to 2, 0x11 to 1)
        private val ISOTP_LEN = Regex("^[0-9A-F]{3}$")
        private val ISOTP_FRAME = Regex("^[0-9A-F]:(.*)$")

        /**
         * Parses a multi-PID reply. 8 data bytes don't fit in one CAN frame, so the adapter usually prints
         * "00A" (length) then "0: 41 0D 3C 0C 1A" / "1: F8 11 4D 00 00 00". Returns pid -> data bytes.
         */
        fun parseMulti(resp: String): Map<Int, IntArray>? {
            val sb = StringBuilder()
            for (raw in resp.split('\r', '\n')) {
                val l = raw.replace(" ", "").uppercase()
                if (l.isEmpty() || ISOTP_LEN.matches(l)) continue
                val data = ISOTP_FRAME.find(l)?.groupValues?.get(1) ?: l
                if (data.all { it in '0'..'9' || it in 'A'..'F' }) sb.append(data) // skips "SEARCHING...", "NO DATA"
            }
            val s = sb.toString()
            val start = s.indexOf("41").takeIf { it >= 0 && it % 2 == 0 } ?: return null
            val b = s.substring(start + 2).chunked(2).map { it.toIntOrNull(16) ?: return null }
            val out = mutableMapOf<Int, IntArray>()
            var k = 0
            while (k < b.size) {
                val len = PID_LEN[b[k]] ?: break
                if (k + len >= b.size) break
                out[b[k]] = IntArray(len) { b[k + 1 + it] }
                k += 1 + len
            }
            return out.ifEmpty { null }
        }

        /** Finds "41 <pid> AA BB…" in an ELM response and returns the data bytes. */
        fun parse(resp: String, pid: String): IntArray? {
            for (raw in resp.split('\r', '\n')) {
                val l = raw.replace(" ", "").uppercase()
                if (!l.startsWith("41$pid")) continue
                val hex = l.substring(4)
                val bytes = hex.chunked(2).filter { it.length == 2 }.mapNotNull { it.toIntOrNull(16) }
                if (bytes.isNotEmpty()) return bytes.toIntArray()
            }
            return null
        }
    }
}
