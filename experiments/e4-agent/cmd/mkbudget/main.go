// mkbudget 模拟控制面签发 dubbox-budget 令牌（SDK 不可自行签发；实验中由 run.sh 调用）。
package main

import (
	"flag"
	"fmt"

	"dubbox.local/experiments/e4/internal/budget"
)

func main() {
	secret := flag.String("secret", "dev-only-placeholder-secret", "shared HMAC secret")
	id := flag.String("id", "tok-1", "budget token id")
	calls := flag.Int64("calls", 3, "max calls")
	bytes := flag.Int64("bytes", 1048576, "max bytes")
	cost := flag.Int64("cost", 500000, "max cost units")
	depth := flag.Int64("depth", 3, "max recursion depth")
	flag.Parse()
	fmt.Println(budget.Issue(*secret, *id, *calls, *bytes, *cost, *depth))
}
