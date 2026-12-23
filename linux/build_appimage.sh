#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${1:-$ROOT/dist-appimage}"
APPDIR="$OUT_DIR/AppDir"

rm -rf "$OUT_DIR"
mkdir -p "$APPDIR/usr/bin" "$APPDIR/usr/lib" "$APPDIR/usr/share/applications" "$APPDIR/usr/share/icons/hicolor/scalable/apps"

python3 -m pip install --upgrade pip pyinstaller -r "$ROOT/windows/requirements.txt"

# Locate real libportaudio.so.2 (and symlink dependencies) to bundle inside the AppImage
REAL_PA="${LIBPORTAUDIO_PATH:-$(ldconfig -p | awk '/libportaudio\.so\.2/{print $NF; exit}')}"
if [ -z "$REAL_PA" ] || [ ! -f "$REAL_PA" ]; then
  echo "ERROR: libportaudio.so.2 not found on build host!" >&2
  exit 1
fi
cp -L "$REAL_PA" "$APPDIR/usr/lib/libportaudio.so.2"
ln -sf libportaudio.so.2 "$APPDIR/usr/lib/libportaudio.so"

# Runtime hook so sounddevice's ctypes.util.find_library("portaudio") finds the bundled libportaudio.so.2
# even on systems where PortAudio is not installed system-wide.
HOOK="$OUT_DIR/rthook_portaudio.py"
cat > "$HOOK" << 'PY'
import ctypes.util
import os
import sys

_orig_find_library = ctypes.util.find_library

def _find_library_with_bundled_portaudio(name):
    if name and "portaudio" in name.lower():
        bases = []
        if hasattr(sys, "_MEIPASS"):
            bases.append(sys._MEIPASS)
        exe_dir = os.path.dirname(os.path.abspath(sys.executable))
        bases.extend([
            exe_dir,
            os.path.join(exe_dir, "..", "lib"),
            os.path.join(exe_dir, "_internal"),
        ])
        for base in bases:
            for fname in ("libportaudio.so.2", "libportaudio.so"):
                candidate = os.path.abspath(os.path.join(base, fname))
                if os.path.isfile(candidate):
                    return candidate
    return _orig_find_library(name)

ctypes.util.find_library = _find_library_with_bundled_portaudio
PY

pyinstaller --noconfirm --clean \
  --onedir \
  --windowed \
  --name onepe-voice \
  --distpath "$OUT_DIR/pyinst-dist" \
  --workpath "$OUT_DIR/pyinst-build" \
  --specpath "$OUT_DIR" \
  --runtime-hook "$HOOK" \
  --paths "$ROOT/windows" \
  --collect-all sounddevice \
  --collect-all _sounddevice_data \
  --hidden-import pynput.keyboard._xorg \
  --hidden-import pynput.mouse._xorg \
  --add-binary "$REAL_PA:." \
  "$ROOT/windows/onepe_gui.py"

cp -a "$OUT_DIR/pyinst-dist/onepe-voice/." "$APPDIR/usr/bin/"

# Strip system audio/IPC libs so the AppImage uses the host ALSA/PulseAudio/PipeWire stack
# and stays compatible across glibc versions.
rm -f "$APPDIR/usr/bin/_internal/libasound.so"* \
      "$APPDIR/usr/bin/_internal/libpulse"*.so* \
      "$APPDIR/usr/bin/_internal/libjack"*.so* \
      "$APPDIR/usr/bin/_internal/libpipewire"*.so* \
      "$APPDIR/usr/bin/_internal/libdbus"*.so* \
      "$APPDIR/usr/bin/_internal/libsystemd"*.so* \
      "$APPDIR/usr/bin/_internal/libstdc++.so"* \
      "$APPDIR/usr/bin/_internal/libgcc_s.so"*

cp "$ROOT/linux/onepe-voice.desktop" "$APPDIR/onepe-voice.desktop"
cp "$ROOT/linux/onepe-voice.desktop" "$APPDIR/usr/share/applications/onepe-voice.desktop"
cp "$ROOT/linux/onepe-voice.svg" "$APPDIR/onepe-voice.svg"
cp "$ROOT/linux/onepe-voice.svg" "$APPDIR/usr/share/icons/hicolor/scalable/apps/onepe-voice.svg"

cat > "$APPDIR/AppRun" << 'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "$0")")"
# Also check Qt/XCB runtime deps
export LD_LIBRARY_PATH="$HERE/usr/lib:$HERE/usr/bin/_internal:$HERE/usr/bin:${LD_LIBRARY_PATH:-}"
exec "$HERE/usr/bin/onepe-voice" "$@"
EOF
chmod +x "$APPDIR/AppRun"

APPIMAGETOOL="$OUT_DIR/appimagetool-x86_64.AppImage"
if ! command -v appimagetool >/dev/null 2>&1; then
  curl -fsSL -o "$APPIMAGETOOL" \
    "https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-x86_64.AppImage"
  chmod +x "$APPIMAGETOOL"
  TOOL="$APPIMAGETOOL"
else
  TOOL="$(command -v appimagetool)"
fi

ARCH=x86_64 APPIMAGE_EXTRACT_AND_RUN=1 "$TOOL" "$APPDIR" "$ROOT/OnePEVoice-x86_64.AppImage"
chmod +x "$ROOT/OnePEVoice-x86_64.AppImage"
ls -lh "$ROOT/OnePEVoice-x86_64.AppImage"
