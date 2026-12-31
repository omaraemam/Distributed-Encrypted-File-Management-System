#!/bin/bash
set -euo pipefail

cd /home/ntu-user/app

# Normalize CRLF if necessary
if file start.sh 2>/dev/null | grep -qi "CRLF"; then
  sed -i 's/\r$//' start.sh
fi

echo "|---------------------------------------------------------------------------------------------"
echo "| [FP] File Partitioner boot"
echo "| [FP] Working dir      : $(pwd)"
echo "| [FP] Java             : $(java -version 2>&1 | head -n 1)"
echo "| [FP] MQTT             : ${MQTT_BROKER:-mqtt-broker}:${MQTT_PORT:-1883}"
echo "| [FP] PARTITION_BASE   : ${PARTITION_BASE:-/data/files}"
echo "| [FP] EXPORT_DIR       : ${EXPORT_DIR:-/export}"
echo "|---------------------------------------------------------------------------------------------"

# Storage directories (run as 1000:1000 per compose)
umask 000
mkdir -p "${PARTITION_BASE:-/data/files}" || true
mkdir -p "${EXPORT_DIR:-/export}" || true

# Ensure ownership and permissive mode (dev-friendly).
# These may be no-ops if we're not root; '|| true' prevents exit.
chown -R 1000:1000 "${PARTITION_BASE:-/data/files}" "${EXPORT_DIR:-/export}" || true
find "${PARTITION_BASE:-/data/files}" -type d -exec chmod 777 {} \; || true
find "${PARTITION_BASE:-/data/files}" -type f -exec chmod 666 {} \; || true
find "${EXPORT_DIR:-/export}"       -type d -exec chmod 777 {} \; || true
find "${EXPORT_DIR:-/export}"       -type f -exec chmod 666 {} \; || true

# Clean stale tmp files that could block atomic writes
find "${PARTITION_BASE:-/data/files}" -maxdepth 1 -type f -name "*.tmp" -delete || true

# Optional: list libs
if [ -d ./lib ]; then
  echo "[FP] Libraries in ./lib:"
  ls -al ./lib || true
fi

OUT_DIR="/tmp/fp-out"
CP="$OUT_DIR:lib/*"

echo "[FP] Compiling sources -> $OUT_DIR ..."
rm -rf "$OUT_DIR" && mkdir -p "$OUT_DIR"
if find src -type f -name '*.java' | grep -q . ; then
  javac -cp "lib/*" -d "$OUT_DIR" $(find src -type f -name '*.java')
else
  echo "[FP] No Java sources found under ./src"
fi
echo "[FP] Compile OK."

MAIN_FILE="$(grep -RIl --include='*.java' 'public static void main' src | head -n 1 || true)"
if [ -z "${MAIN_FILE}" ]; then
  echo "[FP] ERROR: Could not auto-detect a main class."
  exit 1
fi

CLASS_NAME="$(basename "$MAIN_FILE" .java)"
PKG_LINE="$(grep -m1 '^package ' "$MAIN_FILE" || true)"
if [ -n "$PKG_LINE" ]; then
  PKG="$(echo "$PKG_LINE" | sed 's/^package[[:space:]]\+//; s/[[:space:]]*;//')"
  MAIN_CLASS="${PKG}.${CLASS_NAME}"
else
  MAIN_CLASS="${CLASS_NAME}"
fi

echo "[FP] MAIN: $MAIN_CLASS"
echo "[FP] Launching..."
echo "|---------------------------------------------------------------------------------------------"

exec java -cp "$CP" "$MAIN_CLASS"