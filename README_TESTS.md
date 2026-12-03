# Firmware unit tests (host, C++)

All tests run on the development machine — no ESP32, no cross compiler,
just `g++` (or `clang++`). They cover the shared sources under
`firmware/src/` exactly as the ESP-IDF build compiles them (relative
includes), so a host failure is a firmware failure.

## One-liner (build + run all six tests)

```bash
cd firmware/test
g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_nav_message.cpp    -o test_nav_message    && ./test_nav_message
g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_map_frame.cpp      -o test_map_frame      && ./test_map_frame
g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_map_render.cpp    -o test_map_render    && ./test_map_render
g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_map_blit.cpp      -o test_map_blit      && ./test_map_blit
g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_map_reassembly.cpp -o test_map_reassembly && ./test_map_reassembly
g++ -std=c++17 -Wall -Wextra -O2 -I../src -I../src/nav -I../src/ble -I../src/map -I../src/libre-moto test_cross_kotlin.cpp  -o test_cross_kotlin  && ./test_cross_kotlin
```

## What each test covers

| Test | Source under test | Verifies |
|---|---|---|
| `test_nav_message` | `src/nav/nav_message_parse_impl.h` | NavData/Control JSON parser: escapes, surrogates, ranges, malformed input |
| `test_map_frame` | `src/map/map_frame_parse_impl.h` | MapData binary parser: bounds, deltas, strict length |
| `test_map_render` | `src/map/map_render_impl.h` | heading rotation, casing+fill pool budget, marker |
| `test_map_blit` | `src/libre-moto/map_blit.c` | full-frame renderer pixel profile (via `#include "map_blit.c"`) |
| `test_map_reassembly` | `src/ble/map_reassembly.h` | chunk reassembly: magic boundary, timeout fallback, oversize |
| `test_cross_kotlin` | `src/map/map_frame.h` | byte-exact Kotlin↔C++ wire parity (reference bytes emitted by the Kotlin encoder) |

## Output

Each test prints one `PASS <name>` / `FAIL <name>` line per case plus a
final `N passed, M failed`. Exit code 0 = all green.

## Binaries

Compiled test binaries are not committed (root `.gitignore` rule
`firmware/test/test_*`).

## On-device self-test (serial)

With the firmware flashed, the USB serial console accepts `mt0`–`mt3`
(synthetic MapData frames through the full pipeline), `h`/`n`/`m`
(screen jumps), `b<0-100>` (brightness), `b`/`b2` (render benchmarks)
and `{"v":1,"t":...}` NavData JSON — see `serial_cmd.c`.
