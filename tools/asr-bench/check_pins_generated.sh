#!/bin/bash
# Fails (exit 1) when SherpaModelPins.kt is not exactly what lang_pins_kt.py generates from the tracked pins/sherpa_pins.json,
# i.e. someone edited the Kotlin by hand or regenerated from stale inputs. No network, about a second. The unit test
# SherpaPinsDriftTest checks the same values from inside the Gradle gate.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
kt="$here/../../android/app/src/main/kotlin/com/kreativekoala/echonote/service/SherpaModelPins.kt"
tmp="$(mktemp)"; trap 'rm -f "$tmp"' EXIT
python3 -I "$here/lang_pins_kt.py" "$tmp" >/dev/null
if diff -u "$kt" "$tmp"; then echo "SherpaModelPins.kt matches pins/sherpa_pins.json"; else echo "DRIFT: regenerate with tools/asr-bench/lang_pins_kt.py or fix pins/sherpa_pins.json" >&2; exit 1; fi
