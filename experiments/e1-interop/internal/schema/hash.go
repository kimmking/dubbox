// Package schema 计算 Dubbox/1 的 schema-hash：服务 descriptor 的确定性 SHA-256。
// 生产实现里该值由 codegen 写入；实验中在进程启动时从编译进二进制的 descriptor 计算，
// 语义等价：客户端无法自行伪造，必须来自同一份 schema 的编译产物。
package schema

import (
	"crypto/sha256"
	"encoding/hex"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"
	"google.golang.org/protobuf/reflect/protoreflect"

	ordersv1 "dubbox.local/experiments/e1/gen/ordersv1"
)

// Hash 返回给定 FileDescriptor 的确定性哈希（sha256 全 64 位十六进制）。
func Hash(fd protoreflect.FileDescriptor) string {
	fdp := protodesc.ToFileDescriptorProto(fd)
	b, err := proto.MarshalOptions{Deterministic: true}.Marshal(fdp)
	if err != nil {
		panic(err)
	}
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

// OrdersV1 返回 orders.proto 的 schema-hash。
func OrdersV1() string {
	return Hash(ordersv1.File_orders_v1_orders_proto)
}
