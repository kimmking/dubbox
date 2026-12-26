#!/usr/bin/env bash
# P8：真实 Istio（istiod）delta xDS 联调脚本（bench-host 上执行，需 docker/kind/istioctl/kubectl）。
# 前提：kindest/node:v1.31.0、istio/pilot:1.24.2 已 docker pull 并 kind load 到集群节点。
# 用法：bash experiments/istio-xds/run.sh [outDir]
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:-/root/dubbox-p6-results/p8}
ISTIO=${ISTIO_DIR:-/root/istio-1.24.2}
CLUSTER=${KIND_CLUSTER:-dubbox-p8}
J=/usr/lib/jvm/java-21-openjdk-amd64/bin/java

mkdir -p "$OUT"
echo "== 1) kind cluster =="
kind get clusters | grep -q "^$CLUSTER$" || kind create cluster --name "$CLUSTER" --config "$HERE/kind-istio.yaml"
export KUBECONFIG=${KUBECONFIG:-$HOME/.kube/config}
kind get kubeconfig --name "$CLUSTER" > "$OUT/kubeconfig"
export KUBECONFIG="$OUT/kubeconfig"

echo "== 2) istio minimal (需镜像已 load) =="
kubectl -n istio-system get deploy istiod >/dev/null 2>&1 || \
  "$ISTIO/bin/istioctl" install --set profile=minimal -y --manifests "$ISTIO/manifests"
kubectl -n istio-system wait --for=condition=Available deploy/istiod --timeout=180s

echo "== 3) port-forward 15010 =="
( kubectl -n istio-system port-forward svc/istiod 15010:15010 > "$OUT/port-forward.log" 2>&1 & )
sleep 2
ss -ltn | grep -q 15010 || { echo "port-forward failed"; exit 1; }

echo "== 4) p8 service/endpoints =="
kubectl apply -f "$HERE/p8-echo.yaml"

echo "== 5) Java XdsEndpointProbe against real istiod =="
( cd "$ROOT" && JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 mvn -B -q -pl dubbox-resolver-xds -am -DskipTests compile )
CP="$ROOT/dubbox-resolver-xds/target/classes:$ROOT/dubbox-core/target/classes:$(cat /tmp/xds-cp.txt 2>/dev/null || true)"
timeout 25 "$J" -cp "$CP" dev.dubbox.xds.XdsEndpointProbe \
  -addr 127.0.0.1:15010 -service "outbound|8080||echo.p8.svc.cluster.local" -window 6000 \
  > "$OUT/istio-eds-probe.log" 2>&1
cat "$OUT/istio-eds-probe.log"
echo "P8 DONE -> $OUT"
