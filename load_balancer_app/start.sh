#!/usr/bin/env bash
set -euo pipefail

cd /home/ntu-user/app

echo "[LB] Working dir: $(pwd)"
echo "[LB] Java version: $(java -version 2>&1 | head -n1)"

echo "[LB] Checking libraries in ./lib ..."
ls -l lib 2>/dev/null || true

# Normalize CRLF line endings if files came from Windows/OneDrive
if command -v dos2unix >/dev/null 2>&1; then
  echo "[LB] Normalizing line endings (dos2unix) on src/**/*.java ..."
  find src -name "*.java" -print0 | xargs -0 dos2unix -q || true
fi

echo "[LB] Preparing out/ ..."
mkdir -p out
rm -rf out/* || true

echo "[LB] Compiling sources from src/ into out/ ..."
# Compile everything under src into out; use jars during compile if present
if ls lib/*.jar >/dev/null 2>&1; then
  find src -name "*.java" -print0 | xargs -0 javac -encoding UTF-8 -cp "lib/*" -d out
else
  find src -name "*.java" -print0 | xargs -0 javac -encoding UTF-8 -d out
fi

# Verify main class exists (default package)
if [ ! -f out/MainServer.class ]; then
  echo "[LB] ERROR: out/MainServer.class not found after compile."
  echo "[LB] Dump of compiled classes:"
  find out -maxdepth 3 -type f -name "*.class" -print || true
  echo "[LB] Tip: If MainServer has a package declaration, run it using the fully-qualified name."
  exit 1
fi

# Runtime classpath includes out + libs
CLASSPATH="out"
if ls lib/*.jar >/dev/null 2>&1; then
  CLASSPATH="$CLASSPATH:lib/*"
fi

echo "[LB] Using runtime CLASSPATH: $CLASSPATH"
echo "[LB] Starting Load Balancer MainServer..."
exec java -cp "$CLASSPATH" MainServer
