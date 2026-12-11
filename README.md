# Tinkerdash

[![Build](https://github.com/lionblaze55/tinkerdash/actions/workflows/build.yml/badge.svg)](https://github.com/lionblaze55/tinkerdash/actions/workflows/build.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Support on Ko-fi](https://img.shields.io/badge/Support%20on-Ko--fi-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/lionblaze55)

Tinkerdash is a clean, fast OBD-II app for Android, written in Kotlin and Jetpack Compose. It aims for the depth of the classic pro tools, with a calmer interface that's easy to read from the driver's seat. It works with almost any ELM327-compatible adapter over Bluetooth Classic, Bluetooth LE or Wi-Fi.

<p>
  <img src="docs/screenshots/01-dashboard.webp" width="200" alt="Dashboard">
  <img src="docs/screenshots/03-live.webp" width="200" alt="Live data">
  <img src="docs/screenshots/04-diagnose.webp" width="200" alt="Diagnostics">
  <img src="docs/screenshots/16-session.webp" width="200" alt="Drive log">
</p>
<p>
  <img src="docs/screenshots/20-drive-mode-landscape-kline.webp" width="812" alt="Dashboard mode in landscape">
</p>
<p>
  <img src="docs/screenshots/05-modules-and-tests.webp" width="200" alt="All-module scan">
  <img src="docs/screenshots/10-can-monitor.webp" width="200" alt="CAN bus monitor">
  <img src="docs/screenshots/19-performance-quarter.webp" width="200" alt="Quarter mile timer">
  <img src="docs/screenshots/21-j1939-dashboard.webp" width="200" alt="J1939 truck">
</p>

**[⬇ Download the latest APK](https://github.com/lionblaze55/tinkerdash/releases/latest/download/tinkerdash.apk)** · [All releases](https://github.com/lionblaze55/tinkerdash/releases) · [Support on Ko-fi](https://ko-fi.com/lionblaze55)

Runs on Android 7.0 or newer. No adapter yet? Open the app and connect to the built-in simulator.

## Features

**Connect to anything**
- Works with any ELM327-compatible adapter over Bluetooth Classic, Bluetooth LE or Wi-Fi: OBDLink and other STN adapters, Vgate, vLinker, Veepeak, Konnwei and the no-name "v1.5" or "v2.1" clones.
- Supports every OBD-II protocol: CAN 11/29-bit at 500/250k, ISO 9141-2 (with the slow 5-baud start-up), KWP2000 and J1850 PWM/VPW. It also reads **SAE J1939** heavy-duty trucks and finds them automatically.
- Fast polling: on CAN cars it sends up to 6 PIDs per request, talks to the engine ECU directly and uses the ELM response-count shortcut. If the ECU or adapter doesn't support a shortcut, the app turns it off.
- Reconnects on its own after a dropout, such as when cranking the engine cuts power to the adapter.

**See it**
- Editable dashboards made of dials, bars, digital readouts and live graphs, with warning and alarm colours.
- **Dashboard mode:** full-screen, black background for OLED screens, swipeable pages, HUD mirror, keeps the screen awake.
- Live data for every sensor the car reports, each with a 60-second history graph.
- Calculated values: boost/vacuum, instant and trip fuel economy, fuel flow, AFR, power and torque, **airflow estimated from MAP on cars without a MAF sensor**, range on the remaining fuel, and a trip computer.
- **Phone sensors:** GPS speed and altitude, speedometer error, and a G-meter from the accelerometer.
- **Alerts:** a tone and a spoken warning ("Coolant temperature high, 232 degrees") when a value crosses a limit you set.

**Diagnose it**
- Stored, pending and permanent codes from all OBD ECUs, plus freeze frame, readiness, VIN, calibration IDs and ECU names.
- **All-module scan:** ABS, airbag, body, transmission and instrument codes via UDS/KWP2000 on CAN, and you can clear them per module.
- **Mode 06 self-tests** with pass limits, including misfire counts per cylinder. **Mode 05** O2 sensor tests on older cars.
- Calibration checksums (CVN) and how often each emissions monitor runs (in-use performance ratios).
- J1939 DM1 fault codes (SPN/FMI) with descriptions.

**Record it**
- Every drive is logged automatically with its GPS route. Review it on a multi-sensor graph with scrubbing, see the route on a map coloured by any sensor, replay it through the dashboard, or export it to CSV.
- **Performance:** 0–60 / 0–100, quarter mile with 60 ft, 330 ft and ⅛ mile splits and trap speeds, 60–0 braking distance, a road dyno that plots power and torque curves, and a G-meter.

**Extend it**
- **Custom PIDs:** Mode 22 and other manufacturer PIDs with custom headers, using Torque-style equations. You can **import and export Torque-format PID CSV files**.
- **CAN bus monitor:** watch raw broadcast traffic, load a **DBC file** (for example from comma.ai's MIT-licensed opendbc) and put decoded signals like wheel speeds or steering angle on any dashboard.
- **Vehicle profiles:** engine size, fuel type, tank size, weight and drag for each car.
- **Automation:** start automatically when your car's stereo or hands-free connects over Bluetooth, and stop and save the log when it disconnects. There's also a home-screen widget, a Tasker broadcast (`dev.tinkerdash.obd.LIVE_DATA`) and live JSON upload to your own server.
- **Adapter console** and a shareable traffic log for troubleshooting.
- A **built-in simulator** (CAN car, K-line car, J1939 truck, plus a CAN broadcast bus), so every screen works without hardware.

Tinkerdash doesn't bundle anyone else's PID lists or DBC files. You import the files you want to use.

## Build

Requirements: JDK 17+ and Android SDK 36. Clone the repo and open it in Android Studio, or build from the command line:

```
git clone https://github.com/lionblaze55/tinkerdash
cd tinkerdash
```

```
./gradlew :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest    # parser, equation and end-to-end tests against the simulator
./gradlew :app:testDebugUnitTest -Pscreens=true --tests '*ScreenshotTest*'   # renders screens to app/build/screens
```

Releases are built by GitHub Actions: bump `versionName` in `app/build.gradle.kts` and push to `main`, and `.github/workflows/release.yml` tests, builds and publishes `tinkerdash.apk` as a new release (it can also be run from the Actions tab). Add the signing secrets described in that workflow so each release installs over the last; without them the APK is debug-signed.

## Layout

```
core/transport   ClassicBt (SPP + insecure + channel-1 fallbacks), Ble (known UART layouts + auto-detect), Wifi, Demo
core/elm         ElmConnection: prompt framing, fragmentation, echo stripping, timeout resync
core/obd         Monitors (Mode 05/06/09), J1939 decoding, ResponseParser (headers, ISO-TP, legacy), ObdSession (init/negotiation, polling, DTCs, VIN, freeze frame,
                 custom PIDs), Pids (SAE J1979 table), Dtc (+ descriptions, readiness), Expression (Torque equations)
core/data        Units/formatting, settings, vehicle profiles, alerts, session recording, CSV export, Torque CSV import
core/can         DBC parser/decoder and CAN monitor helpers
core/perf        Drag/sprint/brake timers, road dyno, speed-density airflow
core/ObdManager  connection lifecycle, poll planning by subscription, derived values, trip computer
ui/              Compose screens and Canvas gauges
```

`core/` has no Compose dependency, and apart from the Android transports it's plain Kotlin, so it runs in JVM unit tests.

## Adapter tips

- Classic Bluetooth adapters must be paired in Android settings first. The PIN is usually `1234` or `0000`. BLE adapters don't need pairing.
- If an adapter connects but the car doesn't answer, turn the ignition on, or start the engine.
- For cheap clones that time out, turn on **Settings › Slow adapter mode** and set adaptive timing to *Off*.
- K-line cars (most European cars from the late '90s and early 2000s) take 3–5 seconds to start the bus on the first request. This is normal.

## Support

Tinkerdash is free and always will be. If it saved you a trip to the shop, you can buy me a coffee:

[![Support me on Ko-fi](https://img.shields.io/badge/Buy%20me%20a%20coffee-Ko--fi-FF5E5B?style=for-the-badge&logo=ko-fi&logoColor=white)](https://ko-fi.com/lionblaze55)

## License

GPL-3.0-or-later; see [LICENSE](LICENSE). Contributions are welcome: open an issue or a pull request. If you report a connection problem, attach the log from More › Adapter console › Share.
