// 主题 9 差分 fuzz 的 Go 侧执行器（由 spec/conformance/wire_fuzz.py 调用）。
//
// 输入 TSV：每行 id<TAB>header=value<TAB>...（头名小写，模拟「响应头已小写合并」的 wire 形态）。
// 输出 TSV：id<TAB>ok=1 或 id<TAB>code=..<TAB>grpc=..<TAB>grpc_code=..<TAB>http_status=..<TAB>retryable=..
// <TAB>retry_after_ms=..<TAB>fix_hint=..<TAB>detail:<k>=<v>...
// 走的就是 GrpcStatusFrom（Unary/Stream 用的同一函数）与 ErrorFrom 生产路径。
package main

import (
	"bufio"
	"fmt"
	"os"
	"sort"
	"strings"

	dubbox "dubbox.local/sdks/go"
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: fuzzdiff <cases.tsv>")
		os.Exit(2)
	}
	f, err := os.Open(os.Args[1])
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	defer f.Close()
	w := bufio.NewWriter(os.Stdout)
	defer w.Flush()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 1<<20), 1<<20)
	for sc.Scan() {
		line := sc.Text()
		if line == "" {
			continue
		}
		parts := strings.Split(line, "\t")
		h := map[string]string{}
		for _, p := range parts[1:] {
			if k, v, ok := strings.Cut(p, "="); ok {
				h[k] = v
			}
		}
		code := dubbox.GrpcStatusFrom(h)
		out := parts[0] + "\t"
		if code == 0 {
			out += "ok=1"
		} else {
			e := dubbox.ErrorFrom(&dubbox.UnaryResult{Headers: h, GrpcCode: code})
			out += fmt.Sprintf("code=%s\tgrpc=%s\tgrpc_code=%d\thttp_status=%d\tretryable=%t\tretry_after_ms=%d\tfix_hint=%s",
				e.Code, e.Grpc, e.GrpcCode, e.HttpStatus, e.Retryable, e.RetryAfterMs, e.FixHint)
			keys := make([]string, 0, len(e.Details))
			for k := range e.Details {
				keys = append(keys, k)
			}
			sort.Strings(keys)
			for _, k := range keys {
				out += "\tdetail:" + k + "=" + e.Details[k]
			}
		}
		fmt.Fprintln(w, out)
	}
	if err := sc.Err(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
