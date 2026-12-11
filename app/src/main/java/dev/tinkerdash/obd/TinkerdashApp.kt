package dev.tinkerdash.obd

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import dev.tinkerdash.obd.core.ObdManager
import dev.tinkerdash.obd.core.data.SessionStore
import dev.tinkerdash.obd.core.transport.BleTransport
import dev.tinkerdash.obd.core.transport.ClassicBtTransport
import dev.tinkerdash.obd.core.transport.ConnectTarget
import dev.tinkerdash.obd.core.transport.DemoTransport
import dev.tinkerdash.obd.core.transport.Transport
import dev.tinkerdash.obd.core.transport.TransportException
import dev.tinkerdash.obd.core.transport.WifiTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class TinkerdashApp : Application() {
    lateinit var store: Store; private set
    lateinit var obd: ObdManager; private set
    lateinit var sensors: PhoneSensors; private set
    lateinit var alertPlayer: AlertPlayer; private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = Store(this)
        createChannel()
        obd = ObdManager(
            scope = scope,
            transportFactory = ::createTransport,
            settings = { store.settings.value },
            customPids = { store.customPids.value },
            sessions = SessionStore(File(filesDir, "sessions")),
            profile = { store.activeProfile() },
            alertRules = { store.alerts.value },
            dbc = { store.dbc.value },
            onLinkChanged = { up, label -> onLink(up, label) },
        )
        sensors = PhoneSensors(this)
        alertPlayer = AlertPlayer(this).also { it.start(scope) }
        Integrations.start(this, scope)
    }

    private fun createTransport(target: ConnectTarget, log: (String) -> Unit): Transport {
        val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        return when (target) {
            is ConnectTarget.Classic -> {
                if (bt == null || !bt.isEnabled) throw TransportException("Bluetooth is off")
                ClassicBtTransport(bt, target.address, target.name, log)
            }
            is ConnectTarget.Ble -> {
                if (bt == null || !bt.isEnabled) throw TransportException("Bluetooth is off")
                BleTransport(this, bt, target.address, target.name, log)
            }
            is ConnectTarget.Wifi -> WifiTransport(target.host, target.port, log)
            is ConnectTarget.Demo -> DemoTransport(target.legacyKLine, j1939 = target.j1939)
        }
    }

    private fun onLink(up: Boolean, label: String) {
        // Sensor callbacks are registered on the main looper.
        android.os.Handler(mainLooper).post { if (up) sensors.acquire("link") else sensors.release("link") }
        val i = Intent(this, ObdService::class.java)
        if (up) {
            i.putExtra(ObdService.EXTRA_LABEL, label)
            runCatching { ContextCompat.startForegroundService(this, i) }
        } else {
            runCatching { stopService(i) }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Adapter connection", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Tinkerdash is connected to your OBD adapter"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    companion object {
        const val CHANNEL = "link"
        lateinit var instance: TinkerdashApp; private set
    }
}
