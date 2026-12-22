package wifip2p.ui.app.lan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Finds a waiting phone over Bluetooth LE and opens a small stream to it (no system pairing). */
@RequiresApi(29)
@SuppressLint("MissingPermission")
object BlePair {
    private val SERVICE = ParcelUuid(UUID.fromString("7d1c6a52-3f0b-4c8e-9a57-2b1f0c9e4a31"))
    private const val COMPANY = 0xFFFF
    private val main = Handler(Looper.getMainLooper())

    private fun adapter(context: Context) =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }

    fun host(context: Context, name: String, serve: (InputStream, OutputStream) -> Unit): Closeable? {
        val adapter = adapter(context) ?: return null
        val advertiser = adapter.bluetoothLeAdvertiser ?: return null
        val server = adapter.listenUsingInsecureL2capChannel()
        val callback = object : AdvertiseCallback() {}
        val settings = AdvertiseSettings.Builder().setConnectable(true)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build()
        val text = name.toByteArray()
        val info = byteArrayOf((server.psm shr 8).toByte(), server.psm.toByte()) + text.copyOf(minOf(text.size, 24))
        advertiser.startAdvertising(
            settings, AdvertiseData.Builder().addServiceUuid(SERVICE).build(),
            AdvertiseData.Builder().addManufacturerData(COMPANY, info).build(), callback
        )
        Thread {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val timeout = Runnable { runCatching { socket.close() } }
                main.postDelayed(timeout, 45_000)
                runCatching {
                    serve(socket.inputStream, socket.outputStream)
                    Thread.sleep(1_000) // let the answer leave before closing
                }
                main.removeCallbacks(timeout)
                runCatching { socket.close() }
            }
        }.apply { isDaemon = true }.start()
        return Closeable {
            runCatching { advertiser.stopAdvertising(callback) }
            runCatching { server.close() }
        }
    }

    fun scan(context: Context, onFound: (BluetoothDevice, String, Int) -> Unit): Closeable? {
        val scanner = adapter(context)?.bluetoothLeScanner ?: return null
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val info = result.scanRecord?.getManufacturerSpecificData(COMPANY) ?: return
                if (info.size < 2) return
                val psm = ((info[0].toInt() and 255) shl 8) or (info[1].toInt() and 255)
                onFound(result.device, String(info, 2, info.size - 2).ifBlank { "Phone" }, psm)
            }
        }
        scanner.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(SERVICE).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback
        )
        return Closeable { runCatching { scanner.stopScan(callback) } }
    }
}
