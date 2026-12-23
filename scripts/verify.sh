#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "=== [1/5] Building & running native C++20 tests ==="
cmake -S . -B build-native >/dev/null
cmake --build build-native -j
./build-native/run_native_tests

echo ""
echo "=== [2/5] Running JVM unit & replay tests ==="
./gradlew testDebugUnitTest --console=plain

echo ""
echo "=== [3/5] Running Live QA evaluator unit tests ==="
python3 -m unittest discover -s tests -p "test_*.py" -v

echo ""
echo "=== [4/5] Building debug APK ==="
./gradlew assembleDebug --console=plain

APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$APK_PATH" ]]; then
    echo "ERROR: APK not found at $APK_PATH" >&2
    exit 1
fi

echo ""
echo "=== [5/5] Verifying 16 KB ELF page alignment in $APK_PATH ==="
python3 - "$APK_PATH" <<'PY'
import struct, sys, zipfile

apk_path = sys.argv[1]
failed = []
checked = 0

with zipfile.ZipFile(apk_path, "r") as zf:
    so_entries = sorted(n for n in zf.namelist() if n.startswith("lib/") and n.endswith(".so"))
    if not so_entries:
        print("ERROR: No .so files found in APK", file=sys.stderr)
        sys.exit(1)

    for name in so_entries:
        data = zf.read(name)
        if data[:4] != b"\x7fELF":
            failed.append((name, "not an ELF file"))
            continue
        ei_class = data[4]
        if ei_class != 2:
            failed.append((name, f"unexpected ELF class {ei_class} (expected 64-bit arm64-v8a)"))
            continue
        e_phoff = struct.unpack_from("<Q", data, 32)[0]
        e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
        load_aligns = []
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type = struct.unpack_from("<I", data, off)[0]
            if p_type == 1:  # PT_LOAD
                p_align = struct.unpack_from("<Q", data, off + 48)[0]
                load_aligns.append(p_align)
        checked += 1
        bad = [a for a in load_aligns if a < 16384 or (a % 16384) != 0]
        status = "OK" if not bad and load_aligns else "FAIL"
        print(f"  [{status}] {name} PT_LOAD p_align={load_aligns}")
        if bad or not load_aligns:
            failed.append((name, f"misaligned PT_LOAD p_align={load_aligns}"))

if failed:
    print("ERROR: 16 KB ELF alignment check failed:", failed, file=sys.stderr)
    sys.exit(1)

print(f"16 KB ELF alignment verified for {checked}/{checked} native libraries.")
PY

echo ""
echo "=== ALL VERIFICATION CHECKS PASSED ==="
