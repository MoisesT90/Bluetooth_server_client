package com.example.bluetooth_server_client

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.*
import java.io.IOException
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var etMessage: EditText
    private lateinit var btnSend: Button
    private lateinit var btnServer: Button
    private lateinit var btnClient: Button
    private lateinit var spDevices: Spinner
    private lateinit var btnConnect: Button
    private lateinit var scroll: ScrollView

    private val appUuid: UUID = UUID.fromString("47f08a3c-34a9-4a4d-a9b1-1f9a12d8e6d8")

    private val scope = MainScope()

    private val btAdapter: BluetoothAdapter? by lazy {
        getSystemService(BluetoothManager::class.java)?.adapter
    }

    private var serverSocket: BluetoothServerSocket? = null
    private var socket: BluetoothSocket? = null
    private var readerJob: Job? = null

    private val requestEnableBt = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { }

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        loadBondedDevicesIfVisible()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        etMessage = findViewById(R.id.etMessage)
        btnSend = findViewById(R.id.btnSend)
        btnServer = findViewById(R.id.btnServer)
        btnClient = findViewById(R.id.btnClient)
        spDevices = findViewById(R.id.spDevices)
        btnConnect = findViewById(R.id.btnConnect)
        scroll = findViewById(R.id.scroll)

        btnServer.setOnClickListener { startServer() }
        btnClient.setOnClickListener { showClientUi() }
        btnConnect.setOnClickListener { connectToSelected() }
        btnSend.setOnClickListener { send() }
    }

    override fun onStart() {
        super.onStart()
        ensureBluetoothReady()
    }

    override fun onDestroy() {
        super.onDestroy()
        closeAll()
        scope.cancel()
    }

    private fun ensureBluetoothReady() {
        val adapter = btAdapter
        if (adapter == null) {
            toast("Este dispositivo no tiene Bluetooth")
            finish()
            return
        }
        if (!adapter.isEnabled) {
            requestEnableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
        ensureBtPermissions()
    }

    private fun ensureBtPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val needConnect = ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)!= PackageManager.PERMISSION_GRANTED
        val needScan = ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)!= PackageManager.PERMISSION_GRANTED
        if (needConnect || needScan) {
            requestPerms.launch(arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            ))
            return false
        }
        return true
    }

    private fun hasConnectPerm(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun hasScanPerm(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun safeDeviceName(device: BluetoothDevice?): String {
        if (device == null) return "Desconocido"
        return if (hasConnectPerm()) device.name ?: device.address else device.address
    }

    private fun safeCancelDiscovery() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (hasScanPerm()) btAdapter?.cancelDiscovery()
            } else {
                btAdapter?.cancelDiscovery()
            }
        } catch (_: SecurityException) {
        }
    }

    private fun startServer() {
        spDevices.visibility = View.GONE
        btnConnect.visibility = View.GONE

        if (!ensureBtPermissions()) {
            tvStatus.text = "Otorga permisos de Bluetooth para iniciar servidor"
            return
        }

        tvStatus.text = "Servidor: esperando conexión..."
        append("Servidor: escuchando UUID $appUuid")

        scope.launch(Dispatchers.IO) {
            try {
                if (!hasConnectPerm()) {
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Permiso BLUETOOTH_CONNECT requerido"
                        append("Falta permiso BLUETOOTH_CONNECT")
                    }
                    return@launch
                }

                serverSocket = btAdapter?.listenUsingRfcommWithServiceRecord("BTChatDemo", appUuid)

                val tmp = serverSocket?.accept()
                if (tmp != null) {
                    socket = tmp
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Servidor: conectado con ${safeDeviceName(tmp.remoteDevice)}"
                        append("Conectado con ${tmp.remoteDevice.address}")
                    }
                    // Cierra el server (1 a 1)
                    try { serverSocket?.close() } catch (_: IOException) {}
                    serverSocket = null

                    startReaderLoop(tmp)
                } else {
                    withContext(Dispatchers.Main) { tvStatus.text = "Servidor cancelado" }
                }
            } catch (e: IOException) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Error servidor: ${e.message}"
                    append("Error servidor: $e")
                }
            }
        }
    }

    private fun showClientUi() {
        spDevices.visibility = View.VISIBLE
        btnConnect.visibility = View.VISIBLE
        tvStatus.text = "Cliente: selecciona un dispositivo emparejado"
        loadBondedDevicesIfVisible()
    }

    private fun loadBondedDevicesIfVisible() {
        if (spDevices.visibility != View.VISIBLE) return
        if (!ensureBtPermissions()) return

        val adapter = btAdapter ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasConnectPerm()) {
            tvStatus.text = "Permiso BLUETOOTH_CONNECT requerido"
            return
        }

        val bonded = try {
            adapter.bondedDevices?.toList().orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }

        if (bonded.isEmpty()) {
            spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, listOf("—"))
            append("No hay dispositivos emparejados. Empareja desde Ajustes del sistema.")
            return
        }

        val labels = bonded.map { "${safeDeviceName(it)} (${it.address})" }
        spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
    }

    private fun connectToSelected() {
        val adapter = btAdapter ?: return
        val bonded = try {
            adapter.bondedDevices?.toList().orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
        val pos = spDevices.selectedItemPosition
        val device = bonded.getOrNull(pos)
        if (device == null) {
            toast("Selecciona un dispositivo")
            return
        }
        connectToDevice(device)
    }

    private fun connectToDevice(device: BluetoothDevice) {
        if (!ensureBtPermissions()) {
            tvStatus.text = "Otorga permisos de Bluetooth para conectar"
            return
        }

        tvStatus.text = "Cliente: conectando a ${safeDeviceName(device)}..."
        append("Intentando conectar a ${device.address}")

        scope.launch(Dispatchers.IO) {
            try {
                if (!hasConnectPerm()) {
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Permiso BLUETOOTH_CONNECT requerido"
                        append("Falta permiso BLUETOOTH_CONNECT")
                    }
                    return@launch
                }

                safeCancelDiscovery()

                val tmp = device.createRfcommSocketToServiceRecord(appUuid)
                try {
                    tmp.connect()
                } catch (e: IOException) {
                    try { tmp.close() } catch (_: IOException) {}
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "Error al conectar: ${e.message}"
                        append("Error cliente (connect): $e")
                    }
                    return@launch
                }

                socket = tmp
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Cliente: conectado con ${safeDeviceName(device)}"
                    append("Conectado con ${device.address}")
                }
                startReaderLoop(tmp)

            } catch (e: SecurityException) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Permisos insuficientes para conectar"
                    append("SecurityException: $e")
                }
            }
        }
    }


    private fun startReaderLoop(s: BluetoothSocket) {
        readerJob?.cancel()
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                val ins = s.inputStream
                val buffer = ByteArray(1024)
                val sb = StringBuilder()
                while (true) {
                    val n = ins.read(buffer) // bloqueante
                    if (n <= 0) break
                    sb.append(String(buffer, 0, n, Charsets.UTF_8))
                    var idx: Int
                    while (sb.indexOf("\n").also { idx = it } >= 0) {
                        val line = sb.substring(0, idx).trimEnd()
                        sb.delete(0, idx + 1)
                        withContext(Dispatchers.Main) { append("<< $line") }
                    }
                }
            } catch (_: IOException) {
                withContext(Dispatchers.Main) {
                    append("Conexión cerrada")
                    tvStatus.text = "Desconectado"
                }
            } finally {
                closeAll()
            }
        }
    }

    private fun send() {
        val data = etMessage.text.toString()
        if (data.isBlank()) {
            toast("Escribe algo")
            return
        }
        val s = socket
        if (s == null || !s.isConnected) {
            toast("No hay conexión activa")
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                val out = s.outputStream
                out.write((data + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                withContext(Dispatchers.Main) { append(">> $data") }
            } catch (e: IOException) {
                withContext(Dispatchers.Main) {
                    append("Error enviando: $e")
                    tvStatus.text = "Desconectado"
                }
                closeAll()
            }
        }
    }

    private fun closeAll() {
        try { readerJob?.cancel() } catch (_: Exception) {}
        try { socket?.close() } catch (_: IOException) {}
        try { serverSocket?.close() } catch (_: IOException) {}
        socket = null
        serverSocket = null
    }

    private fun append(msg: String) {
        tvLog.append(msg + "\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun toast(m: String) =
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
