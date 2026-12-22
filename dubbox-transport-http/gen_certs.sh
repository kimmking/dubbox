#!/usr/bin/env bash
# 生成 mTLS 所需证书：CA、服务端（SAN localhost/127.0.0.1, serverAuth）、客户端（clientAuth）。
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p certs && cd certs
rm -f ca.key ca.pem ca.srl server.* client.*

openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 365 -subj "/CN=dubbox-bench-ca" >/dev/null 2>&1

openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=localhost" >/dev/null 2>&1
printf 'subjectAltName=DNS:localhost,IP:127.0.0.1,URI:spiffe://dubbox.local/ns/default/sa/conformance-server\nextendedKeyUsage=serverAuth\n' > server.ext
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out server.pem -days 365 -extfile server.ext >/dev/null 2>&1

openssl req -newkey rsa:2048 -nodes -keyout client.key -out client.csr -subj "/CN=dubbox-bench-client" >/dev/null 2>&1
printf 'basicConstraints=CA:FALSE\nextendedKeyUsage=clientAuth\nsubjectAltName=URI:spiffe://dubbox.local/ns/default/sa/conformance-client\n' > client.ext
openssl x509 -req -in client.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out client.pem -days 365 -extfile client.ext >/dev/null 2>&1

# Java 侧只接受 PKCS#8 私钥
openssl pkcs8 -topk8 -nocrypt -in server.key -out server.pk8 2>/dev/null && mv server.pk8 server.key
openssl pkcs8 -topk8 -nocrypt -in client.key -out client.pk8 2>/dev/null && mv client.pk8 client.key

rm -f *.csr *.ext
echo "certs generated in $(pwd)"
