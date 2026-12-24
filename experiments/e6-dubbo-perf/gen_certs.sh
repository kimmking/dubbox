#!/usr/bin/env bash
# ROADMAP 主题 4：生成「本机 TLS 公平对照」证书（CA + 服务端/客户端 PEM + mTLS）。
# 与 dubbox-transport-http/gen_certs.sh 同一套生成逻辑，额外把本机 LAN IP 写入服务端 SAN：
# Dubbo 3.3 Triple 客户端在本机会把 127.0.0.1 连接显示/校验证书为 LAN IP（netty local address 替换），
# 不加这条 SAN 会报 "No subject alternative names matching IP address <lan-ip> found"。
set -euo pipefail
cd "$(dirname "$0")"
OUT="${1:-certs}"
mkdir -p "$OUT" && cd "$OUT"
rm -f ca.key ca.pem ca.srl server.* client.*

LAN_IP=""
if command -v ipconfig >/dev/null 2>&1; then LAN_IP=$(ipconfig getifaddr en0 2>/dev/null || true); fi
if [ -z "$LAN_IP" ] && command -v hostname >/dev/null 2>&1; then LAN_IP=$(hostname -I 2>/dev/null | awk '{print $1}'); fi

openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 365 -subj "/CN=dubbox-e6-ca" >/dev/null 2>&1
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=localhost" >/dev/null 2>&1
SAN="subjectAltName=DNS:localhost,IP:127.0.0.1"
[ -n "$LAN_IP" ] && SAN="$SAN,IP:$LAN_IP"
printf '%s\nextendedKeyUsage=serverAuth\n' "$SAN" > server.ext
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out server.pem -days 365 -extfile server.ext >/dev/null 2>&1
openssl req -newkey rsa:2048 -nodes -keyout client.key -out client.csr -subj "/CN=e6-client" >/dev/null 2>&1
printf 'basicConstraints=CA:FALSE\nextendedKeyUsage=clientAuth\nsubjectAltName=URI:spiffe://dubbox.local/ns/default/sa/conformance-client\n' > client.ext
openssl x509 -req -in client.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out client.pem -days 365 -extfile client.ext >/dev/null 2>&1
# Java / Netty 只接受 PKCS#8 私钥
openssl pkcs8 -topk8 -nocrypt -in server.key -out server.pk8 2>/dev/null && mv server.pk8 server.key
openssl pkcs8 -topk8 -nocrypt -in client.key -out client.pk8 2>/dev/null && mv client.pk8 client.key
rm -f *.csr *.ext *.srl
echo "certs -> $(pwd) (SAN=$SAN)"
