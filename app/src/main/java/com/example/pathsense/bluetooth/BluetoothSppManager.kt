package com.example.pathsense.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.pathsense.model.BtConnectionState
import com.example.pathsense.model.TelemetryPacket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

/**
 * Classic Bluetooth SPP (RFCOMM) reader designed for Arduino Uno R3 + HC-05.
 * Runs reading and auto-reconnect on a dedicated IO worker coroutine loop.
 */
class BluetoothSppManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val parser = SerialPacketParser()

    private val _connectionState = MutableStateFlow<BtConnectionState>(BtConnectionState.Disconnected)
    val connectionState: StateFlow<BtConnectionState> = _connectionState.asStateFlow()

    private val _packets = MutableSharedFlow<TelemetryPacket>(extraBufferCapacity = 32)
    val packets: SharedFlow<TelemetryPacket> = _packets.asSharedFlow()

    private var workerJob: Job? = null
    @Volatile private var activeSocket: BluetoothSocket? = null
    @Volatile private var autoReconnectEnabled: Boolean = true
    @Volatile private var lastTargetAddress: String? = null
    @Volatile private var lastTargetName: String? = null

    fun setAutoReconnect(enabled: Boolean) {
        autoReconnectEnabled = enabled
    }

    fun hasBluetoothPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    @SuppressLint("MissingPermission")
    fun getPairedDevices(): List<BluetoothDevice> {
        if (!hasBluetoothPermission()) return emptyList()
        val adapter = getBluetoothAdapter() ?: return emptyList()
        return runCatching {
            adapter.bondedDevices?.sortedBy {
                val n = it.name.orEmpty()
                if (n.contains("HC-05", ignoreCase = true) || n.contains("HC-06", ignoreCase = true)) 0 else 1
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        if (!hasBluetoothPermission()) {
            _connectionState.value = BtConnectionState.Error("Bluetooth permission required.")
            return
        }
        val name = runCatching { device.name }.getOrNull().takeUnless { it.isNullOrBlank() } ?: device.address
        connectByAddress(device.address, name)
    }

    @SuppressLint("MissingPermission")
    fun connectByAddress(address: String, displayName: String) {
        if (!hasBluetoothPermission()) {
            _connectionState.value = BtConnectionState.Error("Bluetooth permission required.")
            return
        }
        val adapter = getBluetoothAdapter()
        if (adapter == null) {
            _connectionState.value = BtConnectionState.Error("Bluetooth not supported on this device.")
            return
        }
        if (!adapter.isEnabled) {
            _connectionState.value = BtConnectionState.Error("Please enable Bluetooth first.")
            return
        }

        lastTargetAddress = address
        lastTargetName = displayName
        stopWorker()

        workerJob = scope.launch {
            var attempt = 0
            while (isActive) {
                attempt++
                _connectionState.value = if (attempt == 1) {
                    BtConnectionState.Connecting(displayName)
                } else {
                    BtConnectionState.Reconnecting(displayName, attempt)
                }

                var socket: BluetoothSocket? = null
                try {
                    val remote = adapter.getRemoteDevice(address)
                    runCatching { adapter.cancelDiscovery() }
                    socket = remote.createRfcommSocketToServiceRecord(SPP_UUID)
                    activeSocket = socket
                    socket.connect()

                    parser.resetBuffer()
                    attempt = 0
                    _connectionState.value = BtConnectionState.Connected(displayName)

                    val input = socket.inputStream
                    val buffer = ByteArray(256)
                    while (isActive) {
                        val count = input.read(buffer)
                        if (count < 0) throw IOException("Stream closed by HC-05")
                        if (count > 0) {
                            val chunk = String(buffer, 0, count, Charsets.UTF_8)
                            val packetsList = parser.feed(chunk)
                            for (pkt in packetsList) {
                                _packets.tryEmit(pkt)
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    closeQuietly(socket)
                    throw ce
                } catch (e: IOException) {
                    closeQuietly(socket)
                    if (!autoReconnectEnabled || !isActive) {
                        _connectionState.value = BtConnectionState.Error(
                            "Disconnected from $displayName: ${e.message ?: "link lost"}"
                        )
                        return@launch
                    }
                    val backoffMs = (attempt.coerceAtMost(5) * 1500L)
                    delay(backoffMs)
                } catch (e: SecurityException) {
                    closeQuietly(socket)
                    _connectionState.value = BtConnectionState.Error("Bluetooth permission revoked.")
                    return@launch
                } finally {
                    if (activeSocket === socket) activeSocket = null
                    closeQuietly(socket)
                }
            }
        }
    }

    fun disconnect() {
        lastTargetAddress = null
        lastTargetName = null
        stopWorker()
        _connectionState.value = BtConnectionState.Disconnected
    }

    private fun stopWorker() {
        val job = workerJob
        workerJob = null
        closeQuietly(activeSocket)
        activeSocket = null
        job?.cancel()
        parser.resetBuffer()
    }

    private fun closeQuietly(socket: BluetoothSocket?) {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    fun release() {
        disconnect()
        scope.cancel()
    }

    companion object {
        // Standard Serial Port Profile (SPP) UUID for HC-05 / HC-06 modules.
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
