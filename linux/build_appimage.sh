#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${1:-$ROOT/dist-appimage}"
APPDIR="$OUT_DIR/AppDir"

rm -rf "$OUT_DIR"
mkdir -p "$APPDIR/usr/bin" "$APPDIR/usr/share/applications" "$APPDIR/usr/share/icons/hicolor/scalable/apps"

python3 -m pip install --upgrade pip pyinstaller -r "$ROOT/windows/requirements.txt"

# Locate libportaudio for bundling inside the AppImage
PORTAUDIO_LIB="$(python3 - << 'PY'
import ctypes.util, os
p = ctypes.util.find_library("portaudio")
print(p or "")
PY
)"
ADD_BIN=()
if [ -n "$PORTAUDIO_LIB" ]; then
  REAL_PA="$(ldconfig -p | awk '/libportaudio\.so\.2/{print $NF; exit}')"
  if [ -n "$REAL_PA" ] && [ -f "$REAL_PA" ]; then
    ADD_BIN+=(--add-binary "$REAL_PA:.")
  fi
fi

pyinstaller --noconfirm --clean \
  --onedir \
  --name onepe-voice \
  --distpath "$OUT_DIR/pyinst-dist" \
  --workpath "$OUT_DIR/pyinst-build" \
  --specpath "$OUT_DIR" \
  --collect-all sounddevice \
  --collect-all _sounddevice_data \
  "${ADD_BIN[@]}" \
  "$ROOT/windows/onepe_voice.py"

cp -a "$OUT_DIR/pyinst-dist/onepe-voice/." "$APPDIR/usr/bin/"
cp "$ROOT/linux/onepe-voice.desktop" "$APPDIR/onepe-voice.desktop"
cp "$ROOT/linux/onepe-voice.desktop" "$APPDIR/usr/share/applications/onepe-voice.desktop"
cp "$ROOT/linux/onepe-voice.svg" "$APPDIR/onepe-voice.svg"
cp "$ROOT/linux/onepe-voice.svg" "$APPDIR/usr/share/icons/hicolor/scalable/apps/onepe-voice.svg"

cat > "$APPDIR/AppRun" << 'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "$0")")"
export LD_LIBRARY_PATH="$HERE/usr/bin:${LD_LIBRARY_PATH:-}"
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
