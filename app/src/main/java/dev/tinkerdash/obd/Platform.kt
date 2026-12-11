package dev.tinkerdash.obd

import android.Manifest
import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import dev.tinkerdash.obd.core.AlertEvent
import dev.tinkerdash.obd.core.ConnState
import dev.tinkerdash.obd.core.data.MetricCatalog
import dev.tinkerdash.obd.core.data.UnitFormatter
import dev.tinkerdash.obd.core.obd.Calculated
import dev.tinkerdash.obd.core.transport.ConnectTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

// ====================================================================== GPS + accelerometer

/**
 * Phone sensors that feed the same pipeline as the car: GPS speed/altitude (and the route for
 * the log map) and a G-meter from the accelerometer. Runs while an adapter is connected or a
 * screen asks for it (performance timers).
 */
class PhoneSensors(private val app: TinkerdashApp) : LocationListener, SensorEventListener {
    private val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sm = app.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var gpsOn = false
    private var accelOn = false
    private val users = HashSet<String>()

    // G-meter state
    private var gravity = FloatArray(3)
    private var hasLinear = false
    private var smoothLong = 0f
    private var smoothLat = 0f
    private var zeroLong = 0f
    private var zeroLat = 0f
    private var lastPublish = 0L

    fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Synchronized fun acquire(who: String) { users += who; update() }
    @Synchronized fun release(who: String) { users -= who; update() }

    @SuppressLint("MissingPermission")
    @Synchronized fun update() {
        val s = app.store.settings.value
        val want = users.isNotEmpty()
        val wantGps = want && s.gpsLogging && hasLocationPermission()
        if (wantGps && !gpsOn) {
            runCatching {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, this, Looper.getMainLooper())
                gpsOn = true
            }
        } else if (!wantGps && gpsOn) {
            lm.removeUpdates(this); gpsOn = false
        }
        val wantAccel = want && s.gSensor
        if (wantAccel && !accelOn) {
            val lin = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            val acc = lin ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (acc != null) {
                hasLinear = lin != null
                sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME)
                accelOn = true
            }
        } else if (!wantAccel && accelOn) {
            sm.unregisterListener(this); accelOn = false
        }
    }

    /** Treat the current reading as zero (car stationary on level ground). */
    fun calibrate() { zeroLong = smoothLong + zeroLong; zeroLat = smoothLat + zeroLat }

    override fun onLocationChanged(l: Location) {
        val out = HashMap<String, Double>()
        if (l.hasSpeed()) out[Calculated.GPS_SPEED.key] = l.speed * 3.6
        if (l.hasAltitude()) out[Calculated.GPS_ALT.key] = l.altitude
        app.obd.publishExternal(out)
        app.obd.record(mapOf("gps.lat" to l.latitude, "gps.lon" to l.longitude))
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    override fun onSensorChanged(e: SensorEvent) {
        val a = if (hasLinear) e.values.copyOf() else {
            // Remove gravity with a low-pass filter when there's no linear-acceleration sensor.
            for (i in 0..2) gravity[i] = 0.9f * gravity[i] + 0.1f * e.values[i]
            FloatArray(3) { e.values[it] - gravity[it] }
        }
        // Phone faces the driver: forward is out of the back of the phone (-Z).
        val long = -a[2] / 9.81f
        val lat = when (app.store.settings.value.phoneMount) {
            1 -> -a[1] / 9.81f   // landscape, top of phone to the left
            2 -> a[1] / 9.81f    // landscape, top to the right
            else -> a[0] / 9.81f // portrait
        }
        smoothLong = 0.85f * smoothLong + 0.15f * (long - zeroLong)
        smoothLat = 0.85f * smoothLat + 0.15f * (lat - zeroLat)
        val now = System.currentTimeMillis()
        if (now - lastPublish >= 100) {
            lastPublish = now
            app.obd.publishExternal(mapOf(Calculated.G_LONG.key to smoothLong.toDouble(), Calculated.G_LAT.key to smoothLat.toDouble()))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

// ====================================================================== alerts

/** Plays a tone and/or speaks when an alert threshold is crossed. */
class AlertPlayer(private val app: TinkerdashApp) {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val tone by lazy { runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90) }.getOrNull() }

    fun start(scope: CoroutineScope) {
        scope.launch {
            app.obd.alerts.collect { e -> withContext(Dispatchers.Main) { play(e) } }
        }
    }

    fun describe(e: AlertEvent): String {
        val s = app.store.settings.value
        val fmt = UnitFormatter(s)
        val m = MetricCatalog.find(e.rule.key, app.store.customPids.value) ?: return "Alert"
        val unitWord = when (fmt.unit(m)) {
            "°F" -> "degrees"; "°C" -> "degrees"; "V" -> "volts"; "mph" -> "miles per hour"; "km/h" -> "kilometres per hour"
            "psi" -> "p s i"; "rpm" -> "r p m"; "%" -> "percent"; else -> fmt.unit(m)
        }
        return "${m.name} ${if (e.rule.above) "high" else "low"}, ${fmt.format(m, e.value)} $unitWord"
    }

    private fun play(e: AlertEvent) {
        val s = app.store.settings.value
        if (s.alertSounds) tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
        if (s.alertVoice) {
            val text = describe(e)
            val t = tts
            if (t == null) {
                tts = TextToSpeech(app) { status ->
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) { tts?.language = Locale.getDefault(); speak(text) }
                }
            } else if (ttsReady) speak(text)
        }
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "alert-${System.nanoTime()}")
    }
}

// ====================================================================== auto start

/**
 * When the car's own Bluetooth (stereo or hands-free) connects, start talking to the OBD
 * adapter; when it disconnects, stop and save the log. OBD dongles never connect to the phone
 * by themselves, so the car's stereo is the reliable "I'm in the car" signal.
 */
class AutoStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? TinkerdashApp ?: return
        val s = app.store.settings.value
        if (s.autoStartDevice.isBlank()) return
        @Suppress("DEPRECATION")
        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        if (dev?.address != s.autoStartDevice) return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val target = ConnectTarget.decode(s.lastTarget) ?: return
                if (app.obd.state.value is ConnState.Connected || app.obd.state.value is ConnState.Connecting) return
                app.obd.log("Car Bluetooth (${s.autoStartDeviceName.ifBlank { dev.address }}) connected: starting")
                runCatching { app.obd.connect(target) }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (s.autoStopOnDisconnect) {
                app.obd.log("Car Bluetooth disconnected: stopping and saving the log")
                app.obd.disconnect()
            }
        }
    }
}

// ====================================================================== widget

class LiveWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        (context.applicationContext as? TinkerdashApp)?.let { Integrations.renderWidgets(it) }
    }
}

// ====================================================================== broadcast, upload, widget refresh

object Integrations {
    const val ACTION_LIVE = "dev.tinkerdash.obd.LIVE_DATA"

    fun start(app: TinkerdashApp, scope: CoroutineScope) {
        // Tasker/automation broadcast, once a second
        scope.launch {
            while (isActive) {
                delay(1_000)
                if (!app.store.settings.value.broadcastValues) continue
                val st = app.obd.state.value
                if (st !is ConnState.Connected) continue
                val i = Intent(ACTION_LIVE)
                i.putExtra("state", "connected")
                i.putExtra("vehicle", app.store.activeProfile().name)
                for ((k, v) in app.obd.values.value) if (!v.isNaN()) i.putExtra(k, v)
                app.sendBroadcast(i)
            }
        }
        // Web upload
        scope.launch(Dispatchers.IO) {
            var failures = 0
            while (isActive) {
                val s = app.store.settings.value
                delay((s.uploadIntervalS.coerceIn(1, 600) * 1000L) * (1 + minOf(failures, 5)))
                if (s.uploadUrl.isBlank() || app.obd.state.value !is ConnState.Connected) continue
                val body = JSONObject().apply {
                    put("time", System.currentTimeMillis())
                    put("vehicle", app.store.activeProfile().name)
                    app.obd.vehicle.value?.vin?.let { put("vin", it) }
                    put("values", JSONObject().apply { app.obd.values.value.forEach { (k, v) -> if (!v.isNaN() && !v.isInfinite()) put(k, v) } })
                }
                failures = if (post(s.uploadUrl, body.toString())) 0 else failures + 1
            }
        }
        // Widget refresh every 5 s while connected, and on state changes
        scope.launch {
            app.obd.state.collectLatest { st ->
                renderWidgets(app)
                while (st is ConnState.Connected && isActive) { delay(5_000); renderWidgets(app) }
            }
        }
    }

    private fun post(url: String, json: String): Boolean = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 5_000; c.readTimeout = 5_000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(json.toByteArray()) }
        val ok = c.responseCode in 200..299
        c.disconnect()
        ok
    }.getOrDefault(false)

    fun renderWidgets(app: TinkerdashApp) {
        val mgr = AppWidgetManager.getInstance(app)
        val ids = mgr.getAppWidgetIds(ComponentName(app, LiveWidget::class.java))
        if (ids.isEmpty()) return
        val s = app.store.settings.value
        val fmt = UnitFormatter(s)
        val vals = app.obd.values.value
        val rv = RemoteViews(app.packageName, R.layout.widget_live)
        val st = app.obd.state.value
        rv.setTextViewText(R.id.w_status, when (st) {
            is ConnState.Connected -> "Tinkerdash · ${st.target.label}"
            is ConnState.Connecting -> "Tinkerdash · connecting"
            else -> "Tinkerdash · not connected"
        })
        val slots = listOf(R.id.w_v1 to R.id.w_l1, R.id.w_v2 to R.id.w_l2, R.id.w_v3 to R.id.w_l3)
        for ((i, slot) in slots.withIndex()) {
            val m = s.widgetKeys.getOrNull(i)?.let { MetricCatalog.find(it, app.store.customPids.value) }
            rv.setTextViewText(slot.first, if (m == null) "—" else fmt.format(m, vals[m.key]))
            rv.setTextViewText(slot.second, if (m == null) "" else "${m.short} ${fmt.unit(m)}".trim())
        }
        val open = android.app.PendingIntent.getActivity(app, 1, Intent(app, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        rv.setOnClickPendingIntent(R.id.widget_root, open)
        mgr.updateAppWidget(ids, rv)
    }
}
