package dubbox

import (
	"encoding/hex"
	"strings"
	"testing"
)

const testBudgetKeyHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
const goldenBudgetToken = "v1;id=tok-budget-3;calls=3;bytes=1048576;cost=500000;depth=3;exp=4102444800;kid=k1;sig=89ef6d6191d6fff4676e60b11181547f21c4be555dcb89f52d3537ee4fb4cb3b"

func testBudgetKeys(t *testing.T) map[string][]byte {
	t.Helper()
	k, err := hex.DecodeString(testBudgetKeyHex)
	if err != nil {
		t.Fatal(err)
	}
	return map[string][]byte{"k1": k}
}

func TestBudgetSignMatchesGoldenVector(t *testing.T) {
	k := testBudgetKeys(t)["k1"]
	payload := BudgetCanonical("tok-budget-3", 3, 1048576, 500000, 3, 4102444800, "k1")
	tok := payload + ";sig=" + BudgetSign(payload, k)
	if tok != goldenBudgetToken {
		t.Fatalf("golden mismatch:\n got %s\nwant %s", tok, goldenBudgetToken)
	}
}

func TestParseBudgetValidAndNegatives(t *testing.T) {
	keys := testBudgetKeys(t)
	b, e := ParseBudget(goldenBudgetToken, keys, 1798000000)
	if e != nil {
		t.Fatalf("valid token rejected: %v", e)
	}
	if b.ID != "tok-budget-3" || b.Kid != "k1" || b.Calls != 3 || b.Depth != 3 || b.Exp != 4102444800 {
		t.Fatalf("unexpected parse result: %+v", b)
	}

	// 篡改载荷 → bad_signature
	tampered := strings.Replace(goldenBudgetToken, "calls=3", "calls=4", 1)
	if _, e := ParseBudget(tampered, keys, 1798000000); e == nil || e.Details["cause"] != "bad_signature" {
		t.Fatalf("want bad_signature, got %v", e)
	}
	// 过期（now > exp + 30）
	if _, e := ParseBudget(goldenBudgetToken, keys, 4102444800+31); e == nil || e.Details["cause"] != "expired" {
		t.Fatalf("want expired, got %v", e)
	}
	if _, e := ParseBudget(goldenBudgetToken, keys, 4102444800+30); e != nil {
		t.Fatalf("within skew should be valid: %v", e)
	}
	// 未知 kid（含服务端未配置任何密钥 → fail-closed）
	if _, e := ParseBudget(goldenBudgetToken, map[string][]byte{}, 1798000000); e == nil ||
		e.Details["cause"] != "unknown_kid" || e.GrpcCode != 3 || e.HttpStatus != 400 {
		t.Fatalf("want unknown_kid 3/400, got %v", e)
	}
	// 畸形
	for _, bad := range []string{
		"v1;calls=3;id=tok;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=00",
		"v1;id=tok;calls=x;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=0000000000000000000000000000000000000000000000000000000000000000",
		"v1;id=tok;calls=1;bytes=1;cost=1;depth=1;exp=1;kid=k1;sig=89EF6D6191D6FFF4676E60B11181547F21C4BE555DCB89F52D3537EE4FB4CB3B",
		"",
	} {
		if _, e := ParseBudget(bad, keys, 1798000000); e == nil || e.Details["cause"] != "malformed" {
			t.Fatalf("token=%q want malformed, got %v", bad, e)
		}
	}
}
