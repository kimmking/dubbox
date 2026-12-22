module dubbox.local/experiments/e4

go 1.26.0

require (
	connectrpc.com/connect v1.21.1
	dubbox.local/experiments/e1 v0.0.0
	golang.org/x/net v0.35.0
	google.golang.org/genproto/googleapis/rpc v0.0.0-20251202230838-ff82c1b0f217
	google.golang.org/grpc v1.72.0
	google.golang.org/protobuf v1.36.11
)

require (
	golang.org/x/sys v0.30.0 // indirect
	golang.org/x/text v0.22.0 // indirect
)

replace dubbox.local/experiments/e1 => ../e1-interop
