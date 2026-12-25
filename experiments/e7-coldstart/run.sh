#!/usr/bin/env bash
# ROADMAP 主题 10（冷启动 / 体积 / 内存 + native-image）本机度量脚本。
# 五种形态：JVM(G1 / ZGC / Serial, Zulu 25)、jlink 裁剪运行时（32 MB）、GraalVM native-image（需 GRAALVM_HOME）。
# 产物：build/coldstart-app.jar（202 KB）、build/jlink-image（32 MB）、build/coldstart-native（30.9 MB）；
# 结果：results/startup-matrix.jsonl（measure.py）。
# 用法：run.sh [outDir] [rounds=2]
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUTDIR=${1:-$HERE/results}
ROUNDS=${2:-2}
CERTS=${CERT_DIR:-$ROOT/dubbox-transport-http/certs}
export PATH=/opt/homebrew/bin:$PATH
MVN=${MVN:-mvn}
ZULU=${ZULU_JAVA:-$(command -v java)}
GV=${GRAALVM_HOME:-/tmp/gvm/graalvm-jdk-25.0.4+7.1/Contents/Home}
[ -x "$GV/bin/native-image" ] || { echo "GRAALVM_HOME set? missing $GV/bin/native-image" >&2; exit 2; }

mkdir -p "$HERE/build/classes" "$HERE/build/logs" "$OUTDIR"

echo "== build kernel classes + app jar ==" >&2
( cd "$ROOT" && "$MVN" -o -q -pl dubbox-core,dubbox-codec-proto,dubbox-transport-http -am install -DskipTests )
CP="$ROOT/dubbox-core/target/classes:$ROOT/dubbox-codec-proto/target/classes:$ROOT/dubbox-transport-http/target/classes"
javac -cp "$CP" -d "$HERE/build/classes" "$HERE"/src/*.java
jar cfe "$HERE/build/coldstart-app.jar" dev.dubbox.coldstart.ColdStartServer \
  -C "$HERE/build/classes" . \
  -C "$ROOT/dubbox-core/target/classes" . \
  -C "$ROOT/dubbox-codec-proto/target/classes" . \
  -C "$ROOT/dubbox-transport-http/target/classes" .
echo "app jar: $(ls -l "$HERE/build/coldstart-app.jar" | awk '{print $5}') bytes" >&2

echo "== jlink custom runtime ==" >&2
rm -rf "$HERE/build/jlink-image"
jlink --add-modules java.base,java.net.http,jdk.crypto.ec \
  --strip-debug --no-header-files --no-man-pages --compress=zip-6 \
  --output "$HERE/build/jlink-image"
echo "jlink image: $(du -sh "$HERE/build/jlink-image" | cut -f1)" >&2

echo "== GraalVM native-image build ==" >&2
rm -f "$HERE/build/coldstart-native"
( cd "$HERE" && "$GV/bin/native-image" -cp build/coldstart-app.jar -o build/coldstart-native \
    dev.dubbox.coldstart.ColdStartServer --no-fallback --enable-https > build/logs/native-image-build.log 2>&1 )
echo "native binary: $(ls -l "$HERE/build/coldstart-native" | awk '{print $5}') bytes" >&2

echo "== measure matrix ==" >&2
python3 "$HERE/measure.py" "$OUTDIR/startup-matrix.jsonl" "$CERTS" \
  "$CP:$HERE/build/classes" "$HERE/build/coldstart-app.jar" "$ZULU" \
  "$HERE/build/jlink-image/bin/java" "$HERE/build/coldstart-native" "$ROUNDS" | grep '^{'

echo "SIZES: app_jar=$(stat -f %z "$HERE/build/coldstart-app.jar") jlink=$(du -sk "$HERE/build/jlink-image" | cut -f1)k native=$(stat -f %z "$HERE/build/coldstart-native")" | tee "$OUTDIR/sizes.txt"
echo "E7 COLDSTART DONE -> $OUTDIR" >&2