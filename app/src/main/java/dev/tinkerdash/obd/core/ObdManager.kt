package dev.tinkerdash.obd.core

import dev.tinkerdash.obd.core.can.CanFrame
import dev.tinkerdash.obd.core.can.Dbc
import dev.tinkerdash.obd.core.data.AlertRule
import dev.tinkerdash.obd.core.data.AppSettings
import dev.tinkerdash.obd.core.data.CustomPid
import dev.tinkerdash.obd.core.data.History
import dev.tinkerdash.obd.core.data.SessionData
import dev.tinkerdash.obd.core.data.SessionStore
import dev.tinkerdash.obd.core.data.VehicleProfile
import dev.tinkerdash.obd.core.elm.ElmConnection
import dev.tinkerdash.obd.core.obd.AdapterInfo
import dev.tinkerdash.obd.core.obd.Calculated
import dev.tinkerdash.obd.core.obd.Dtc
import dev.tinkerdash.obd.core.obd.Expression
import dev.tinkerdash.obd.core.obd.FreezeFrame
import dev.tinkerdash.obd.core.obd.InitOptions
import dev.tinkerdash.obd.core.obd.ObdSession
import dev.tinkerdash.obd.core.obd.Pids
import dev.tinkerdash.obd.core.obd.Readiness
import dev.tinkerdash.obd.core.obd.TestResult
import dev.tinkerdash.obd.core.obd.VehicleInfo
import dev.tinkerdash.obd.core.perf.SpeedDensity
import dev.tinkerdash.obd.core.transport.ConnectTarget
import dev.tinkerdash.obd.core.transport.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

sealed class ConnState {
    data object Disconnected : ConnState()
    data class Connecting(val target: ConnectTarget, val step: String, val reconnecting: Boolean = false) : ConnState()
    data class Connected(val target: ConnectTarget, val info: AdapterInfo, val transport: String) : ConnState()
    data class Failed(val target: ConnectTarget, val message: String) : ConnState()
    data class Replaying(val title: String, val progress: Float, val speed: Float) : ConnState()
}

data class LogLine(val time: Long, val text: String, val kind: Kind = Kind.INFO) {
    enum class Kind { INFO, TX, RX, ERROR }
    val clock: String get() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(time))
}

/** Fired when a value crosses an alert threshold. */
data class AlertEvent(val rule: AlertRule, val value: Double, val time: Long)

/** Live view of raw CAN traffic for the bus monitor screen. */
data class SniffedId(val id: Long, val data: IntArray, val count: Int, val hz: Float, val changedMask: Int)

/**
 * App-wide owner of the adapter connection. Screens declare which metrics they want via
 * [subscribe]; the poll loop works out the minimal set of requests, batches them, decodes,
 * derives calculated values, checks alerts, records the session and publishes [values].
 */
class ObdManager(
    private val scope: CoroutineScope,
    private val transportFactory: (ConnectTarget, (String) -> Unit) -> Transport,
    private val settings: () -> AppSettings,
    private val customPids: () -> List<CustomPid>,
    val sessions: SessionStore,
    private val profile: () -> VehicleProfile = { VehicleProfile("default", "My car") },
    private val alertRules: () -> List<AlertRule> = { emptyList() },
    private val dbc: () -> Dbc? = { null },
    private val onLinkChanged: (connected: Boolean, label: String) -> Unit = { _, _ -> },
) {
    private val _state = MutableStateFlow<ConnState>(ConnState.Disconnected)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _values = MutableStateFlow<Map<String, Double>>(emptyMap())
    /** Latest values in canonical units, keyed by metric key. */
    val values: StateFlow<Map<String, Double>> = _values.asStateFlow()

    private val histories = ConcurrentHashMap<String, History>()
    fun history(key: String): History = histories.getOrPut(key) { History() }

    private val _log = MutableStateFlow<List<LogLine>>(emptyList())
    val log: StateFlow<List<LogLine>> = _log.asStateFlow()

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _vehicle = MutableStateFlow<VehicleInfo?>(null)
    val vehicle: StateFlow<VehicleInfo?> = _vehicle.asStateFlow()

    private val _alerts = MutableSharedFlow<AlertEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val alerts: SharedFlow<AlertEvent> = _alerts.asSharedFlow()

    private val _sniff = MutableStateFlow<Map<Long, SniffedId>>(emptyMap())
    val sniffed: StateFlow<Map<Long, SniffedId>> = _sniff.asStateFlow()

    @Volatile var consoleMode = false
    @Volatile var logTraffic = false
    /** Raw bus monitor screen is open: stream everything instead of polling. */
    @Volatile var sniffing = false

    private val subscriptions = ConcurrentHashMap<String, Set<String>>()
    private var job: Job? = null
    private var transport: Transport? = null
    private var session: ObdSession? = null
    private var recorder: SessionStore.Recorder? = null
    @Volatile private var userDisconnect = false

    // trip computer
    private var tripDistance = 0.0
    private var tripFuel = 0.0
    private var tripTime = 0.0
    private var lastTick = 0L

    // alert state: rule id -> currently tripped
    private val tripped = HashMap<String, Boolean>()

    val connected get() = _state.value is ConnState.Connected
    val adapterInfo: AdapterInfo? get() = (_state.value as? ConnState.Connected)?.info
    val isJ1939: Boolean get() = session?.isJ1939 == true

    fun log(text: String, kind: LogLine.Kind = LogLine.Kind.INFO) {
        val l = _log.value
        _log.value = (if (l.size > 600) l.drop(150) else l) + LogLine(System.currentTimeMillis(), text, kind)
    }

    fun subscribe(owner: String, keys: Set<String>) { subscriptions[owner] = keys }
    fun unsubscribe(owner: String) { subscriptions.remove(owner) }

    fun resetTrip() {
        tripDistance = 0.0; tripFuel = 0.0; tripTime = 0.0
        publish(mapOf(Calculated.TRIP_DISTANCE.key to 0.0, Calculated.TRIP_FUEL.key to 0.0, Calculated.TRIP_TIME.key to 0.0))
    }

    /** Values from the phone itself (GPS, accelerometer). Recorded like everything else. */
    fun publishExternal(update: Map<String, Double>) {
        if (_state.value is ConnState.Replaying) return
        publish(update)
        // GPS-only speedometer error needs both sides.
        val v = _values.value
        val obd = v["01.0D"]; val gps = v[Calculated.GPS_SPEED.key]
        if (obd != null && gps != null && gps > 15 && update.containsKey(Calculated.GPS_SPEED.key)) {
            publish(mapOf(Calculated.SPEED_ERROR.key to (obd - gps) / gps * 100))
        }
    }

    /** Record-only values (GPS coordinates) that don't belong on gauges. */
    fun record(update: Map<String, Double>) {
        val t = System.currentTimeMillis()
        recorder?.let { r -> update.forEach { (k, v) -> r.record(t, k, v) } }
    }

    // ------------------------------------------------------------------ connection lifecycle

    fun connect(target: ConnectTarget) {
        stopReplay()
        disconnect(silent = true)
        userDisconnect = false
        job = scope.launch {
            var attempt = 0
            var everConnected = false
            while (isActive && !userDisconnect) {
                val reconnecting = everConnected || attempt > 0
                try {
                    runConnection(target, reconnecting) { everConnected = true; attempt = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Connection error: ${e.message}", LogLine.Kind.ERROR)
                    cleanup()
                    val canRetry = settings().autoReconnect && everConnected && attempt < 6 && !userDisconnect
                    if (!canRetry) {
                        _state.value = ConnState.Failed(target, e.message ?: "Connection failed")
                        onLinkChanged(false, target.label)
                        return@launch
                    }
                    attempt++
                    _state.value = ConnState.Connecting(target, "Connection lost · retrying ($attempt)", reconnecting = true)
                    // Cranking the engine browns out most adapters; give them time to boot.
                    delay(1_500L * attempt)
                }
            }
        }
    }

    fun disconnect(silent: Boolean = false) {
        userDisconnect = true
        job?.cancel()
        job = null
        cleanup()
        if (!silent) _state.value = ConnState.Disconnected
        onLinkChanged(false, "")
    }

    private fun cleanup() {
        recorder?.let { r ->
            r.distanceKm = tripDistance - recorderTripBase
            r.fuelL = tripFuel - recorderFuelBase
            r.finish()
        }
        recorder = null
        _recording.value = false
        runCatching { transport?.close() }
        transport = null
        session = null
        tripped.clear()
        // Don't leave stale live readings on gauges; trip figures survive reconnects.
        _values.value = _values.value.filterKeys { it.startsWith("trip.") }
    }

    private var recorderTripBase = 0.0
    private var recorderFuelBase = 0.0

    private suspend fun runConnection(target: ConnectTarget, reconnecting: Boolean, onUp: () -> Unit) {
        val s = settings()
        _state.value = ConnState.Connecting(target, "Opening link", reconnecting)
        val t = transportFactory(target) { log(it) }
        transport = t
        t.connect()
        val elm = ElmConnection(t) { log(it, LogLine.Kind.ERROR) }
        elm.traffic = { tx, rx ->
            if (logTraffic) { log(tx, LogLine.Kind.TX); log(rx, LogLine.Kind.RX) }
        }
        val sess = ObdSession(elm) { log(it) }
        val opts = InitOptions(
            protocol = s.protocol,
            adaptiveTiming = s.adaptiveTiming,
            multiPid = s.multiPid,
            targetEngine = s.targetEngine,
            fastResponses = s.fastResponses,
            customInit = s.customInit.split(';', '\n').map { it.trim() }.filter { it.isNotEmpty() },
            slowAdapter = s.slowAdapter,
        )
        val info = sess.initialize(opts) { step -> _state.value = ConnState.Connecting(target, step, reconnecting) }
        session = sess
        _state.value = ConnState.Connected(target, info, t.description)
        info.voltage?.let { publish(mapOf(Calculated.VOLTAGE.key to it)) }
        onUp()
        onLinkChanged(true, target.label)

        if (s.recordSessions) {
            recorder = sessions.startRecording().also {
                it.adapter = info.chipLabel + " · " + t.description
                it.protocol = info.protocol.label
            }
            recorderTripBase = tripDistance
            recorderFuelBase = tripFuel
            _recording.value = true
        }
        runCatching { sess.readVehicleInfo() }.getOrNull()?.let {
            _vehicle.value = it
            recorder?.vehicle = it.vin ?: ""
        }
        pollLoop(sess)
    }

    // ------------------------------------------------------------------ polling

    private suspend fun pollLoop(sess: ObdSession) {
        var cycle = 0L
        var lastVoltage = 0L
        lastTick = System.currentTimeMillis()
        var failures = 0
        while (currentCoroutineContext().isActive && !userDisconnect) {
            if (consoleMode) { delay(200); continue }
            if (sniffing) { sniffLoop(sess); continue }
            val keys = subscriptions.values.flatten().toSet()

            // Listening to broadcast CAN signals from a DBC replaces polling while they're on screen.
            val canKeys = keys.filter { it.startsWith("can.") }
            val d = dbc()
            if (canKeys.isNotEmpty() && d != null && sess.adapterIsCan()) {
                listenLoop(sess, d, canKeys.toSet())
                continue
            }

            var gotAny = false
            val now0 = System.currentTimeMillis()
            if (sess.isJ1939) {
                val got = sess.pollJ1939()
                if (got.isNotEmpty()) { publish(got); gotAny = true }
            } else {
                val plan = plan(keys, sess.supported)
                val pids = plan.fast + if (cycle % 8 == 0L) plan.slow else emptyList()
                if (pids.isNotEmpty()) {
                    val batches = if (sess.multiPid) batch(pids, sess.maxBatch) else pids.map { listOf(it) }
                    for (b in batches) {
                        if (consoleMode || userDisconnect || sniffing) break
                        val res = sess.queryPids(b)
                        if (res.isNotEmpty()) gotAny = true
                        val time = System.currentTimeMillis()
                        val out = HashMap<String, Double>()
                        for ((pid, data) in res) {
                            val def = Pids.byPid[pid] ?: continue
                            val v = runCatching { def.decode(data) }.getOrNull() ?: continue
                            out[def.key] = v
                        }
                        if (out.isNotEmpty()) publish(out, time)
                    }
                }
                if (plan.customs.isNotEmpty() && cycle % 2 == 0L) {
                    for (c in plan.customs) {
                        val data = sess.queryCustom(c.request, c.header) ?: continue
                        val v = runCatching { Expression.parse(c.equation).eval(data) }.getOrNull() ?: continue
                        gotAny = true
                        publish(mapOf(c.key to v))
                    }
                }
                if (pids.isEmpty() && plan.customs.isEmpty()) gotAny = true
            }
            if (!sess.isJ1939 && (now0 - lastVoltage > 4_000 || (Calculated.VOLTAGE.key in keys && now0 - lastVoltage > 1_500))) {
                sess.readVoltage()?.let { publish(mapOf(Calculated.VOLTAGE.key to it)) }
                lastVoltage = now0
            }
            derive()

            if (!gotAny) {
                failures++
                if (failures == 8) log("No data from the car for a while (ignition off?)", LogLine.Kind.ERROR)
            } else failures = 0
            if (!(transport?.isOpen ?: false)) throw IllegalStateException("Link closed")

            cycle++
            delay(if (keys.isEmpty()) 250 else 5)
        }
    }

    private fun ObdSession.adapterIsCan() = protocol.isCan && !isJ1939

    private suspend fun listenLoop(sess: ObdSession, d: Dbc, keys: Set<String>) {
        val signals = keys.mapNotNull { d.signal(it) }
        if (signals.isEmpty()) { delay(250); return }
        val byId = signals.groupBy { it.messageId }
        log("Listening to ${byId.size} CAN message(s) for ${signals.size} signal(s)")
        var lastDerive = 0L
        sess.monitorCan(byId.keys, until = {
            userDisconnect || consoleMode || sniffing || subscriptions.values.flatten().toSet().filter { it.startsWith("can.") }.toSet() != keys
        }) { f ->
            val sigs = byId[f.id] ?: return@monitorCan
            val out = HashMap<String, Double>()
            for (s in sigs) s.decode(f.data)?.let { out[s.key] = it }
            publish(out)
            val now = System.currentTimeMillis()
            if (now - lastDerive > 250) { derive(); lastDerive = now }
        }
    }

    private suspend fun sniffLoop(sess: ObdSession) {
        if (!sess.adapterIsCan()) { delay(300); return }
        val stats = HashMap<Long, SniffedId>()
        val first = HashMap<Long, Long>()
        var lastPush = 0L
        sess.monitorCan(null, until = { !sniffing || userDisconnect }) { f: CanFrame ->
            val now = System.currentTimeMillis()
            val prev = stats[f.id]
            val count = (prev?.count ?: 0) + 1
            val start = first.getOrPut(f.id) { now }
            var changed = 0
            if (prev != null) for (i in f.data.indices) if (i < prev.data.size && prev.data[i] != f.data[i]) changed = changed or (1 shl i)
            stats[f.id] = SniffedId(f.id, f.data, count, if (now > start) count * 1000f / (now - start) else 0f, changed)
            if (now - lastPush > 200) { _sniff.value = HashMap(stats); lastPush = now }
        }
        _sniff.value = HashMap(stats)
    }

    private data class Plan(val fast: List<Int>, val slow: List<Int>, val customs: List<CustomPid>)

    private fun plan(keys: Set<String>, supported: Set<Int>): Plan {
        val wanted = LinkedHashSet<Int>()
        val customs = customPids()
        val needAir = { if (0x10 in supported) wanted += 0x10 else wanted.addAll(listOf(0x0B, 0x0C, 0x0F)) }
        for (k in keys) {
            when {
                k.startsWith("01.") -> k.substring(3).toIntOrNull(16)?.let { wanted += it }
                k == Calculated.BOOST.key -> { wanted += 0x0B; wanted += 0x33 }
                k == Calculated.AFR.key -> wanted += if (0x44 in supported) 0x44 else 0x24
                k == Calculated.POWER.key || k == Calculated.MAF_EST.key -> needAir()
                k == Calculated.TORQUE_EST.key -> { wanted += 0x62; wanted += 0x63 }
                k == Calculated.RANGE.key -> { wanted += 0x2F; wanted += 0x0D; if (0x5E in supported) wanted += 0x5E else needAir() }
                k == Calculated.SPEED_ERROR.key -> wanted += 0x0D
                k in Calculated.NEEDS_FUEL || k.startsWith("trip.") -> {
                    if (0x5E in supported) wanted += 0x5E else needAir()
                    wanted += 0x0D
                }
            }
        }
        // While recording, always keep a core set flowing so every log is useful.
        if (recorder != null) wanted += listOf(0x0C, 0x0D, 0x05, 0x04, 0x11)
        val usable = wanted.filter { it in supported }
        val slow = usable.filter { Pids.byPid[it]?.slow == true }
        val fast = usable - slow.toSet()
        return Plan(fast, slow, customs.filter { it.key in keys })
    }

    /** Known-length PIDs are batched; unknown-length ones go alone so the reply can be split. */
    private fun batch(pids: List<Int>, max: Int): List<List<Int>> {
        val known = pids.filter { Pids.dataLength(it) != null }
        val unknown = pids - known.toSet()
        return known.chunked(max.coerceIn(1, 6)) + unknown.map { listOf(it) }
    }

    private fun publish(update: Map<String, Double>, time: Long = System.currentTimeMillis()) {
        if (update.isEmpty()) return
        val m = HashMap(_values.value)
        for ((k, v) in update) {
            m[k] = v
            history(k).add(time, v.toFloat())
            recorder?.record(time, k, v)
        }
        _values.value = m
        checkAlerts(update, time)
    }

    private fun checkAlerts(update: Map<String, Double>, time: Long) {
        val rules = alertRules()
        if (rules.isEmpty()) return
        for (r in rules) {
            if (!r.enabled) continue
            val v = update[r.key] ?: continue
            if (v.isNaN()) continue
            val over = if (r.above) v >= r.threshold else v <= r.threshold
            // Hysteresis: re-arm only once the value has moved back 2% past the threshold.
            val clear = if (r.above) v < r.threshold - kotlin.math.abs(r.threshold) * 0.02 else v > r.threshold + kotlin.math.abs(r.threshold) * 0.02
            val was = tripped[r.id] == true
            if (over && !was) { tripped[r.id] = true; _alerts.tryEmit(AlertEvent(r, v, time)) }
            else if (clear && was) tripped[r.id] = false
        }
    }

    private fun derive() {
        val v = _values.value
        val p = profile()
        val fuel = p.fuelType
        val now = System.currentTimeMillis()
        val dt = ((now - lastTick) / 1000.0).coerceIn(0.0, 2.0)
        lastTick = now
        val out = HashMap<String, Double>()

        v["01.0B"]?.let { map -> out[Calculated.BOOST.key] = map - (v["01.33"] ?: 101.3) }
        val lambda = v["01.44"] ?: v["01.24"]
        lambda?.let { out[Calculated.AFR.key] = it * fuel.stoich }

        // Airflow: the MAF sensor if the car has one, otherwise speed-density from MAP/RPM/IAT.
        val maf = v["01.10"] ?: run {
            val rpm = v["01.0C"]; val map = v["01.0B"]
            if (rpm != null && map != null) SpeedDensity.mafGs(rpm, map, v["01.0F"] ?: 25.0, p).also { out[Calculated.MAF_EST.key] = it } else null
        }
        // ~1.32 hp per g/s of air on petrol (stoichiometric, typical BSFC); 1 hp = 0.7457 kW
        maf?.let { out[Calculated.POWER.key] = it * 1.32 * 0.7457 * (14.7 / fuel.stoich).coerceAtMost(1.6) }
        val pct = v["01.62"]; val ref = v["01.63"]
        if (pct != null && ref != null) out[Calculated.TORQUE_EST.key] = pct / 100 * ref

        val fuelRate = v["01.5E"] ?: maf?.let { it * 3600.0 / (fuel.stoich * fuel.densityGL) }
        val speed = v["01.0D"]
        if (fuelRate != null) {
            out[Calculated.FUEL_RATE.key] = fuelRate
            if (speed != null) out[Calculated.ECONOMY.key] = if (speed > 3) fuelRate / speed * 100 else Double.NaN
        }
        if (speed != null) {
            tripDistance += speed * dt / 3600.0
            recorder?.let { if (speed > it.maxSpeed) it.maxSpeed = speed }
        }
        if (fuelRate != null) tripFuel += fuelRate * dt / 3600.0
        tripTime += dt
        out[Calculated.TRIP_DISTANCE.key] = tripDistance
        out[Calculated.TRIP_FUEL.key] = tripFuel
        out[Calculated.TRIP_TIME.key] = tripTime
        val tripL100 = if (tripDistance > 0.1) tripFuel / tripDistance * 100 else null
        tripL100?.let { out[Calculated.TRIP_ECONOMY.key] = it }
        if (tripTime > 5) out[Calculated.TRIP_AVG_SPEED.key] = tripDistance / tripTime * 3600
        // Range: remaining fuel at this trip's consumption (or a conservative 10 L/100 km before there's data).
        v["01.2F"]?.let { level ->
            val l100 = tripL100?.takeIf { tripDistance > 2 } ?: 10.0
            out[Calculated.RANGE.key] = level / 100 * p.tankL / l100 * 100
        }
        recorder?.let { it.distanceKm = tripDistance - recorderTripBase; it.fuelL = tripFuel - recorderFuelBase }

        val m = HashMap(_values.value)
        for ((k, x) in out) {
            m[k] = x
            if (!x.isNaN() && !k.startsWith("trip.")) {
                history(k).add(now, x.toFloat())
                recorder?.record(now, k, x)
            }
        }
        _values.value = m
        checkAlerts(out, now)
    }

    // ------------------------------------------------------------------ replay

    private var replayJob: Job? = null

    /** Play a recorded drive back through the live pipeline, so dashboards and alerts work on it. */
    fun startReplay(data: SessionData, speed: Float = 1f) {
        disconnect(silent = true)
        stopReplay()
        val events = data.series.flatMap { (k, s) -> s.first.indices.map { Triple(s.first[it], k, s.second[it].toDouble()) } }
            .filter { !it.second.startsWith("gps.lat") && !it.second.startsWith("gps.lon") }
            .sortedBy { it.first }
        if (events.isEmpty()) return
        val end = events.last().first.coerceAtLeast(1)
        replayJob = scope.launch {
            _state.value = ConnState.Replaying(data.summary.title, 0f, speed)
            var i = 0
            val wall0 = System.currentTimeMillis()
            while (isActive && i < events.size) {
                val target = ((System.currentTimeMillis() - wall0) * speed).toLong()
                val batch = HashMap<String, Double>()
                while (i < events.size && events[i].first <= target) { batch[events[i].second] = events[i].third; i++ }
                if (batch.isNotEmpty()) publish(batch)
                _state.value = ConnState.Replaying(data.summary.title, (target.toFloat() / end).coerceIn(0f, 1f), speed)
                delay(50)
            }
            _state.value = ConnState.Disconnected
            _values.value = emptyMap()
        }
    }

    fun stopReplay() {
        if (replayJob == null) return
        replayJob?.cancel(); replayJob = null
        _state.value = ConnState.Disconnected
        _values.value = emptyMap()
    }

    // ------------------------------------------------------------------ on-demand operations

    private fun requireSession(): ObdSession = session ?: throw IllegalStateException("Not connected")

    suspend fun readDtcs(): List<Dtc> = requireSession().readDtcs().also { log("Read ${it.size} trouble code(s)") }
    suspend fun clearDtcs(): Boolean = requireSession().clearDtcs().also { log(if (it) "Trouble codes cleared" else "Clear codes: no confirmation from ECU") }
    suspend fun readReadiness(): Readiness? = requireSession().readReadiness()
    suspend fun readFreezeFrame(): FreezeFrame? = requireSession().readFreezeFrame()
    suspend fun readVehicleInfo(): VehicleInfo = requireSession().readVehicleInfo().also { _vehicle.value = it }
    suspend fun readMode06(progress: (String) -> Unit = {}): List<TestResult> = requireSession().readMode06(progress)
    suspend fun readMode05(progress: (String) -> Unit = {}): List<TestResult> = requireSession().readMode05(progress)
    suspend fun readEmissionsInfo(): ObdSession.EmissionsInfo = requireSession().readEmissionsInfo()
    suspend fun scanModules(progress: (Int, Int, Int) -> Unit): List<ObdSession.Module> = requireSession().scanModules(progress)
    suspend fun clearModule(m: ObdSession.Module): Boolean = requireSession().clearModule(m).also { log("Clear module %03X: %s".format(m.requestId, if (it) "ok" else "no confirmation")) }

    suspend fun console(cmd: String): String {
        val s = requireSession()
        log(cmd, LogLine.Kind.TX)
        val r = s.raw(cmd)
        log(r, LogLine.Kind.RX)
        return r
    }

    suspend fun testCustom(c: CustomPid): String {
        val s = requireSession()
        val data = s.queryCustom(c.request, c.header) ?: return "No response"
        val hex = data.joinToString(" ") { "%02X".format(it) }
        val v = runCatching { Expression.parse(c.equation).eval(data) }
        return v.fold({ "Bytes: $hex → %.3f".format(it) }, { "Bytes: $hex · equation error: ${it.message}" })
    }
}
