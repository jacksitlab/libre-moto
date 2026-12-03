# Libre-Moto

An open-source navigation/map display for motorcycle handlebars, built on the **ESP32-S3 + round touch display** hardware. Currently supports the **CrowPanel 2.1"** (ST7701S, 480×480) and the **Waveshare AMOLED 1.75C** (CO5300, 466×466) is in progress. All input is **touch** (tap / hold / swipe).

🌐 [Website](https://libre-moto.org) · [Docs](docs/) · [Issues](https://github.com/jacksitlab/libre-moto/issues)

The display receives navigation data (turn instructions + a minimalistic vector map) via **Bluetooth Low Energy** from a smartphone (osmAnd + companion app) and shows them **glove-friendly** and **without distraction**, with a minimalist interface that keeps the focus on the road.

The board ships with a **serial self-test** (`mt0` – `mt3`) that drives the full BLE pipeline from a terminal, so you can verify the map renderer, state machine, and touch UI without a phone. See `README_TESTS.md`.

## Status: Phases A + B.1 + C.1 + C.2 (app v1) done. Next: Waveshare AMOLED support + B.2

- [x] **Phase 0** — Protocol & hardware specs, repo structure, starter firmware
- [x] **Phase A** — Display & UI (LVGL 9.5, touch gestures, state machine)
- [x] **Phase B** — BLE GATT server (NavData, Status, MapData, Control) + heartbeat
- [x] **C.1** — MapData binary parser + LVGL map renderer (roads as twin-edge lines, route as filled white line)
- [x] **C.2** — **Android companion app** (Kotlin, XML, BLE client, osmAnd AIDL + Mock sources, byte-exact encoders)
- [ ] **Waveshare AMOLED 1.75C** — CO5300 QSPI display driver + CST9217 touch HAL in progress
- [ ] **B.2** — Robustness & stress tests (100 writes/5s, reconnect <5s)
- [ ] **Phase D** — UX polish (auto-dim, auto-off, transitions)
- [ ] **Phase E** — v0.1.0 release (firmware + APK)

## Architecture decision

```
┌──────────────────┐        BLE GATT (JSON + binary)         ┌────────────────┐
│  Smartphone      │  ───  C1 NavData (JSON, 1-2 Hz) ───►   │     ESP32      │
│                  │  ───  C4 MapData (binary, 2-4 KB) ─►   │  S3 + display  │
│  osmAnd (nav)    │  ◄──  C2 Status (JSON) ─────────────   │ (ST7701 480²)  │
│ + Companion app  │  ◄──  C5 Control (JSON) ────────────   │  LVGL + BLE    │
└──────────────────┘                                        └────────────────┘
```

**Principles:**
- **Phone = brain.** The phone knows the route (osmAnd), projects the map into screen coordinates, and sends finished vector data. The display only renders.
- **No map tiles, no routing computation** on the ESP32 — minimal RAM/flash budget, clean BLE transfers.
- **Open source (GPLv3)** — firmware and phone app are copyleft (deliberate: no closed product may be built from Libre-Moto code).

## Hardware

- **MCU:** ESP32-S3R8 (dual-core LX7, 240 MHz, 8 MB PSRAM, 16 MB flash)
- **Display:** 2.1" RGB 480×480 IPS, **ST7701S**, **round**, ~460 nits (backlight LED)
- **Touch:** **CST816** (CST8x family) over I2C — sole input device (tap / hold / swipe)
- **Knob/encoder:** none on this board revision (PCF8574 P5 unused)
- **I/O expander:** PCF8574 (I2C, 0x21) for reset/IRQ signals
- **Power:** 5 V USB-C

Details in [`docs/hardware.md`](docs/hardware.md).

## Repository layout

```
├── LICENSE                  # GPLv3
├── README.md
├── docs/
│   ├── hardware.md          # CrowPanel pinmap, boot sequence, libraries
│   ├── protocol.md          # BLE + JSON + binary protocol (canonical)
│   ├── design.md            # UI screens, state machine, colors
│   └── partition_table/     # elecrow_s3 partition scheme (boards.txt + csv)
├── firmware/
│   ├── esp-idf/            # ESP-IDF project (the firmware build) — main/, hal/ board drivers
│   ├── src/libre-moto/     # config.h + generated assets (logo/icon/maneuver/vehicle)
│   ├── src/nav/             # NavState struct + hand-rolled JSON parser + tests
│   ├── src/ble/             # GATT server (NavData, Status, MapData, Control)
│   ├── src/map/             # MapData binary frame (protocol.md §4)
│   ├── test/                # native C++ unit tests (g++ — no hardware needed)
│   └── libraries/           # vendored lvgl 9.5.0 + lv_conf.h (the only IDF external component)
├── README_TESTS.md          # firmware host tests: build & run guide
└── app/                     # Android companion app (Kotlin, classic XML, minSdk 29)
    ├── build.gradle.kts     # Gradle Kotlin DSL, single module
    ├── src/main/java/de/jacksitlab/libremoto/
    │   ├── MainActivity.kt  # UI + BLE + NavSource wiring
    │   ├── ble/BleController.kt   # GATT client (scan, MTU, notify, writes)
    │   ├── protocol/NavData.kt    # JSON encoder (protocol.md §2)
    │   ├── protocol/MapFrame.kt   # binary frame encoder (protocol.md §4)
    │   └── bridge/
    │       ├── NavSource.kt       # data contract for the BLE sender
    │       ├── MockNavSource.kt   # canned route — bring-up without osmAnd
    │       └── OsmAndNavSource.kt # live nav data via osmAnd AIDL API
    ├── src/main/aidl/net/osmand/aidl/  # vendored osmAnd AIDL API (client copy, self-contained)
    └── src/test/.../         # JVM unit tests (geometry, encoder, pbf parser)
```

The osmAnd AIDL client copy lives under `app/src/main/aidl/net/osmand/aidl/` (187 self-contained `.aidl` + `.java` sources, no `OsmAnd-core` dependency, same shape as OsmAnd's own [Telegram module](https://github.com/osmandapp/OsmAnd/tree/master/OsmAnd-telegram)).

## Setup Dev Env

The firmware builds with **ESP-IDF** (v5.3 or v6.x):

```bash
cd firmware/esp-idf
idf.py set-target esp32s3
idf.py build
idf.py -p /dev/ttyACM0 flash monitor
```

The Arduino IDE project is gone (the sketch was retired after the
ESP-IDF port reached feature parity on hardware); `firmware/src/` keeps
the shared protocol/render sources + generated assets that BOTH the
IDF build and the host tests compile from.

## Roadmap / milestones

| Phase | Goal | Gate |
|---|---|---|
| **0** ✅ | Docs, protocol, repo structure, starter sketch | These files complete + basic display init works |
| **A** ✅ | Display, UI, map renderer, state machine **without** phone | Serial mock shows all screens |
| **B** ✅ (B.1) | BLE server, heartbeat, reconnect, stress test | GATT server verified end-to-end with nRF Connect (B.2 stress pending) |
| **C** ✅ | Android companion (osmAnd + BLE) | C.1: map renderer ✓ · C.2: app v1 ✓ (ble, mock+osmand sources, encoders) — auf dem Gerät ausrollen |
| **D** | UX polish (brightness, auto-dim, auto-off) | Brightness via swipe (done as debug), auto-dim after 30 s |
| **E** | **v0.1.0** release | Firmware binary + APK, GitHub release |

## Development

### Firmware

- **Build system:** ESP-IDF v5.3+ (project root `firmware/esp-idf/`), version-adaptive — builds on v5.3.2 and v6.0.x.
- **Board drivers:** `firmware/esp-idf/main/hal/` — one file set per board (currently CrowPanel: ST7701 RGB panel, CST816 touch, PCF8574 expander). A new board = a new hal file set, selected in `main/CMakeLists.txt`.
- **Display:** LVGL 9.5 (vendored under `firmware/libraries/lvgl`, built as an IDF component; `LV_USE_FLOAT=0` → all coordinates are `int32_t`).
- **JSON parsing:** hand-rolled (no ArduinoJson) — see `firmware/src/nav/nav_message_parse_impl.h`. This keeps the firmware build free of template bloat.
- **Native unit tests (no hardware needed):**
  ```bash
  cd firmware/test
  g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_nav_message.cpp -o /tmp/tnm && /tmp/tnm
  g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_map_frame.cpp  -o /tmp/tmf && /tmp/tmf
  ```
  Full guide (all six tests) in [`README_TESTS.md`](README_TESTS.md).

### Phone app (Phase C — implemented in `app/`)

- **Language:** Kotlin, classic XML layouts (no Jetpack Compose).
- **Android:** `minSdk 29` (Android 10), `targetSdk 34` (Android 14).
- **Navigation source contract:** `bridge.NavSource` — swappable
  - `MockNavSource` — deterministic canned route (device bring-up, no osmAnd, no GPS).
  - `OsmAndNavSource` — reads turn text + distance + battery live from osmAnd via the official **AIDL API** (`net.osmand.aidl.OsmandAidlService`), no Broadcast-parsing, no proprietary core.
  - A third source (Organic Maps, Navit, …) needs no BLE changes.
- **Wire format:** `protocol.NavData` (JSON, protocol §2) + `protocol.MapFrame` (binary, §4) — byte-exact mirrors of the firmware, cross-checked by `firmware/test/test_cross_kotlin.cpp`.
- **Build system:** Gradle 9 + Kotlin DSL, single module. `scripts/gradle-local.sh` fetches the Gradle distribution named in `gradle-wrapper.properties` (the wrapper jar is not committed) — set `JAVA_HOME` to a JDK 17 and run `scripts/gradle-local.sh assembleDebug` from anywhere.
- **BLE:** platform `BluetoothLeScanner` + `BluetoothGatt`; the phone requests MTU 512, the display caps at 256 (protocol.md §1), MapData chunked to fit.
- **License:** GPLv3 (firmware **and** phone app). Copyleft deliberately chosen.

## License

[GNU GPLv3](LICENSE) — all source code is open source; redistribution/forks are only allowed under GPLv3 (intentional: no closed product).

## Credits & references

- Hardware: [Elecrow CrowPanel 2.1"](https://www.elecrow.com/crowpanel-2-1inch-hmi-esp32-rotary-display-480-480-ips-round-touch-knob-screen.html)
- Display stack: [Arduino_GFX](https://github.com/moononournation/Arduino_GFX), [LVGL 9](https://lvgl.io)
- BLE: classic **Bluedroid API** shipped with [esp32-arduino](https://github.com/espressif/arduino-esp32) core ≥ 3.3 (see `firmware/src/ble/ble_link.h`)
- Touch: [Adafruit CST8XX](https://github.com/adafruit/Adafruit_CST8XX)
- Navigation engine: [osmAnd](https://osmand.net)

"Beeline" and "Beeline Moto II" are trademarks of their respective owners. Libre-Moto is an independent project and is not affiliated with, endorsed by, or sponsored by Beeline.

## Issues & contributing

File issues [on this repo](https://github.com/jacksitlab/libre-moto/issues). PRs are welcome, especially for Phases A–C.
