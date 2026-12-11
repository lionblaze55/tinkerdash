package dev.tinkerdash.obd.core.data

import dev.tinkerdash.obd.core.can.Dbc
import dev.tinkerdash.obd.core.obd.Calculated
import dev.tinkerdash.obd.core.obd.J1939
import dev.tinkerdash.obd.core.obd.Metric
import dev.tinkerdash.obd.core.obd.ObdProtocol
import dev.tinkerdash.obd.core.obd.Pids
import dev.tinkerdash.obd.core.obd.Quantity
import java.util.Locale
import kotlin.math.abs

enum class PressureUnit(val label: String) { PSI("psi"), KPA("kPa"), BAR("bar") }
enum class EconomyUnit(val label: String) { MPG_US("mpg"), MPG_UK("mpg (UK)"), L_100KM("L/100 km"), KM_L("km/L") }
enum class ThemeMode { SYSTEM, DARK, LIGHT }
enum class FuelType(val label: String, val stoich: Double, val densityGL: Double) {
    GASOLINE("Gasoline", 14.7, 745.0),
    DIESEL("Diesel", 14.5, 832.0),
    E85("E85", 9.8, 785.0),
}

data class AppSettings(
    val imperial: Boolean = true,
    val pressureUnit: PressureUnit = PressureUnit.PSI,
    val economyUnit: EconomyUnit = EconomyUnit.MPG_US,
    val theme: ThemeMode = ThemeMode.DARK,
    // adapter
    val protocol: ObdProtocol = ObdProtocol.AUTO,
    val adaptiveTiming: Int = 1,
    val multiPid: Boolean = true,
    val targetEngine: Boolean = true,
    val fastResponses: Boolean = true,
    val slowAdapter: Boolean = false,
    val customInit: String = "",
    val autoReconnect: Boolean = true,
    // behaviour
    val autoConnect: Boolean = false,
    val dashboardOnConnect: Boolean = false,
    val keepScreenOn: Boolean = true,
    val recordSessions: Boolean = true,
    val hudMirror: Boolean = false,
    val lastTarget: String? = null,
    // vehicle
    val activeProfile: String = "default",
    // phone sensors
    val gpsLogging: Boolean = true,
    val gSensor: Boolean = true,
    /** How the phone is mounted, for the G-meter: 0 portrait, 1 landscape (top to the left), 2 landscape (top to the right). */
    val phoneMount: Int = 0,
    // alerts
    val alertSounds: Boolean = true,
    val alertVoice: Boolean = true,
    // automation & integrations
    val autoStartDevice: String = "",       // Bluetooth address of the car stereo / hands-free that triggers auto-start
    val autoStartDeviceName: String = "",
    val autoStopOnDisconnect: Boolean = true,
    val broadcastValues: Boolean = false,
    val uploadUrl: String = "",
    val uploadIntervalS: Int = 5,
    val widgetKeys: List<String> = listOf("01.0C", "01.0D", "01.05"),
)

/** Per-car settings used for calculations the ECU doesn't report directly. */
data class VehicleProfile(
    val id: String,
    val name: String,
    val fuelType: FuelType = FuelType.GASOLINE,
    val displacementL: Double = 2.0,
    /** Volumetric efficiency for MAP-based airflow on cars without a MAF sensor. ~0.80–0.90 NA, higher with boost already in MAP. */
    val volumetricEfficiency: Double = 0.85,
    val tankL: Double = 60.0,
    val weightKg: Double = 1500.0,
    /** Drag coefficient × frontal area (m²), for the dyno. A typical sedan is 0.6–0.7. */
    val cdA: Double = 0.65,
    val rollingResistance: Double = 0.015,
    val vin: String = "",
)

/** A threshold that triggers a sound/spoken warning. Thresholds are canonical units. */
data class AlertRule(
    val id: String,
    val key: String,
    val above: Boolean,
    val threshold: Double,
    val enabled: Boolean = true,
)

data class CustomPid(
    val id: String,
    val name: String,
    val short: String,
    val request: String,
    val header: String,
    val equation: String,
    val min: Double,
    val max: Double,
    val unit: String,
    val decimals: Int = 1,
) {
    val key get() = "custom.$id"
    fun metric() = Metric(key, name, short.ifBlank { name.take(10) }, Quantity.NONE, min, max, decimals, unitLabel = unit, category = "Custom")
}

enum class TileStyle(val label: String) { DIAL("Dial"), BAR("Bar"), DIGITAL("Digital"), GRAPH("Graph") }

data class Tile(
    val id: String,
    val key: String,
    val style: TileStyle,
    val wide: Boolean = false,
    /** Thresholds in canonical units (°C, km/h, kPa...). The gauge turns amber/red above them. */
    val warn: Double? = null,
    val alarm: Double? = null,
)

data class DashPage(val id: String, val name: String, val tiles: List<Tile>)

/** Everything a gauge can show, resolved at runtime against what the car supports. */
object MetricCatalog {
    fun all(custom: List<CustomPid>, dbc: Dbc? = null): List<Metric> =
        Pids.ALL.map { it.metric() } + Calculated.ALL + custom.map { it.metric() } + (dbc?.allSignals?.map { it.metric() } ?: emptyList())

    fun find(key: String, custom: List<CustomPid>, dbc: Dbc? = null): Metric? =
        Pids.ALL.firstOrNull { it.key == key }?.metric()
            ?: Calculated.ALL.firstOrNull { it.key == key }
            ?: custom.firstOrNull { it.key == key }?.metric()
            ?: dbc?.signal(key)?.metric()

    /** Whether the connected car can provide [m]. Null [supported] means not connected: show everything. */
    fun available(m: Metric, supported: Set<Int>?): Boolean {
        if (supported == null) return true
        return when (m.key) {
            Calculated.FUEL_RATE.key, Calculated.TRIP_FUEL.key -> 0x5E in supported || 0x10 in supported
            Calculated.ECONOMY.key, Calculated.TRIP_ECONOMY.key -> 0x0D in supported && (0x5E in supported || 0x10 in supported)
            Calculated.AFR.key -> 0x44 in supported || 0x24 in supported
            Calculated.VOLTAGE.key, Calculated.TRIP_TIME.key -> true
            Calculated.MAF_EST.key -> 0x0B in supported && 0x0C in supported && 0x10 !in supported
            Calculated.POWER.key -> 0x10 in supported || (0x0B in supported && 0x0C in supported)
            Calculated.BOOST.key -> 0x0B in supported || J1939.PSEUDO_PIDS == supported
            Calculated.OIL_PRESSURE.key -> J1939.PSEUDO_PIDS == supported
            else -> when {
                m.key.startsWith("custom.") || m.key.startsWith("can.") || m.key in Calculated.PHONE -> true
                else -> m.pids.all { it in supported }
            }
        }
    }
}

/** Converts canonical metric values for display and formats them. */
class UnitFormatter(val s: AppSettings) {

    fun unit(m: Metric): String = m.unitLabel ?: unit(m.quantity)

    fun unit(q: Quantity): String = when (q) {
        Quantity.NONE, Quantity.COUNT -> ""
        Quantity.PERCENT -> "%"
        Quantity.TEMPERATURE -> if (s.imperial) "°F" else "°C"
        Quantity.SPEED -> if (s.imperial) "mph" else "km/h"
        Quantity.PRESSURE -> s.pressureUnit.label
        Quantity.RPM -> "rpm"
        Quantity.VOLTAGE -> "V"
        Quantity.ANGLE -> "°"
        Quantity.AIRFLOW -> "g/s"
        Quantity.TIME -> ""
        Quantity.MINUTES -> "min"
        Quantity.DISTANCE -> if (s.imperial) "mi" else "km"
        Quantity.FUEL_RATE -> if (s.imperial) "gal/h" else "L/h"
        Quantity.CURRENT -> "mA"
        Quantity.TORQUE -> if (s.imperial) "lb·ft" else "N·m"
        Quantity.LAMBDA -> "λ"
        Quantity.AFR -> ": 1"
        Quantity.ECONOMY -> s.economyUnit.label
        Quantity.VOLUME -> if (s.imperial) "gal" else "L"
        Quantity.ALTITUDE -> if (s.imperial) "ft" else "m"
        Quantity.ACCEL -> "g"
        Quantity.POWER -> if (s.imperial) "hp" else "kW"
    }

    fun convert(q: Quantity, v: Double): Double = when (q) {
        Quantity.TEMPERATURE -> if (s.imperial) v * 9 / 5 + 32 else v
        Quantity.SPEED -> if (s.imperial) v * 0.621371 else v
        Quantity.DISTANCE -> if (s.imperial) v * 0.621371 else v
        Quantity.PRESSURE -> when (s.pressureUnit) {
            PressureUnit.PSI -> v * 0.145038
            PressureUnit.KPA -> v
            PressureUnit.BAR -> v / 100
        }
        Quantity.FUEL_RATE -> if (s.imperial) v * 0.264172 else v
        Quantity.VOLUME -> if (s.imperial) v * 0.264172 else v
        Quantity.TORQUE -> if (s.imperial) v * 0.737562 else v
        Quantity.ECONOMY -> economy(v)
        Quantity.ALTITUDE -> if (s.imperial) v * 3.28084 else v
        Quantity.POWER -> if (s.imperial) v * 1.34102 else v
        else -> v
    }

    private fun economy(l100: Double): Double = when (s.economyUnit) {
        EconomyUnit.L_100KM -> l100
        EconomyUnit.MPG_US -> if (l100 > 0.01) 235.215 / l100 else 99.9
        EconomyUnit.MPG_UK -> if (l100 > 0.01) 282.481 / l100 else 99.9
        EconomyUnit.KM_L -> if (l100 > 0.01) 100 / l100 else 99.9
    }.coerceAtMost(99.9)

    /** Gauge range in display units. Economy is special: MPG ranges are inverted relative to L/100 km. */
    fun range(m: Metric): Pair<Double, Double> {
        if (m.quantity == Quantity.ECONOMY) {
            return when (s.economyUnit) {
                EconomyUnit.L_100KM -> 0.0 to 30.0
                EconomyUnit.KM_L -> 0.0 to 30.0
                else -> 0.0 to 60.0
            }
        }
        if (m.quantity == Quantity.PRESSURE && m.key == Calculated.BOOST.key) {
            return when (s.pressureUnit) {
                PressureUnit.PSI -> -15.0 to 30.0
                PressureUnit.KPA -> -100.0 to 200.0
                PressureUnit.BAR -> -1.0 to 2.0
            }
        }
        val a = convert(m.quantity, m.min)
        val b = convert(m.quantity, m.max)
        return niceRange(minOf(a, b), maxOf(a, b))
    }

    /** Round a converted range outward to tidy numbers (0..149 mph -> 0..150). */
    private fun niceRange(lo: Double, hi: Double): Pair<Double, Double> {
        val span = hi - lo
        if (span <= 0) return lo to hi
        val mag = Math.pow(10.0, Math.floor(Math.log10(span)))
        val step = if (span / mag < 3) mag / 10 else mag / 2
        return Math.floor(lo / step + 1e-9) * step to Math.ceil(hi / step - 1e-9) * step
    }

    fun decimals(m: Metric): Int = when {
        m.quantity == Quantity.PRESSURE && s.pressureUnit == PressureUnit.BAR -> 2
        m.quantity == Quantity.PRESSURE && s.pressureUnit == PressureUnit.PSI -> maxOf(m.decimals, 1)
        else -> m.decimals
    }

    fun display(m: Metric, canonical: Double?): Double? =
        canonical?.takeIf { !it.isNaN() }?.let { convert(m.quantity, it) }

    fun format(m: Metric, canonical: Double?): String {
        val v = display(m, canonical) ?: return "—"
        if (m.quantity == Quantity.TIME) return duration(v)
        val d = decimals(m)
        val s = String.format(Locale.US, "%.${d}f", v)
        return if (s.startsWith("-") && abs(v) < 0.5 * Math.pow(10.0, -d.toDouble())) s.substring(1) else s
    }

    fun withUnit(m: Metric, canonical: Double?): String {
        val u = unit(m)
        val v = format(m, canonical)
        return if (u.isEmpty() || v == "—") v else "$v $u"
    }

    companion object {
        fun duration(seconds: Double): String {
            val t = seconds.toLong().coerceAtLeast(0)
            val h = t / 3600; val m = (t % 3600) / 60; val sec = t % 60
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
        }
    }
}
