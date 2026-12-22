// agent 是 MCP Host + LLM 工具调用循环：
// 启动 MCP stdio 服务端（生成的 tools）→ 把 tools 原样交给 LLM → 执行 tool_calls → 把结果/错误体回灌。
// 支持 expect=normal（正常工具调用）与 expect=budget（预算超限被模型理解）。
package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"strings"
	"time"
)

type mcpTool struct {
	Name        string         `json:"name"`
	Description string         `json:"description"`
	InputSchema map[string]any `json:"inputSchema"`
}

type mcpContent struct {
	Type string `json:"type"`
	Text string `json:"text"`
}

type mcpCallResult struct {
	Content []mcpContent `json:"content"`
	IsError bool         `json:"isError"`
}

type toolCall struct {
	ID       string `json:"id"`
	Type     string `json:"type"`
	Function struct {
		Name      string `json:"name"`
		Arguments string `json:"arguments"`
	} `json:"function"`
}

type chatMsg struct {
	Role       string     `json:"role"`
	Content    string     `json:"content,omitempty"`
	ToolCalls  []toolCall `json:"tool_calls,omitempty"`
	ToolCallID string     `json:"tool_call_id,omitempty"`
}

type llmChoice struct {
	FinishReason string  `json:"finish_reason"`
	Message      chatMsg `json:"message"`
}

type llmResp struct {
	Choices []llmChoice `json:"choices"`
	Usage   struct {
		PromptTokens     int `json:"prompt_tokens"`
		CompletionTokens int `json:"completion_tokens"`
		TotalTokens      int `json:"total_tokens"`
	} `json:"usage"`
}

type Step struct {
	Round     int             `json:"round"`
	Tool      string          `json:"tool"`
	Arguments json.RawMessage `json:"arguments"`
	IsError   bool            `json:"is_error"`
	Result    string          `json:"result"`
	ElapsedMs int64           `json:"elapsed_ms"`
}

type Result struct {
	Prompt       string          `json:"prompt"`
	Expect       string          `json:"expect"`
	Model        string          `json:"model"`
	MCPToolCount int             `json:"mcp_tool_count"`
	ToolNames    []string        `json:"tool_names"`
	Steps        []Step          `json:"steps"`
	Rounds       int             `json:"rounds"`
	BudgetError  map[string]any  `json:"budget_error,omitempty"`
	FinalAnswer  string          `json:"final_answer"`
	Messages     []chatMsg       `json:"messages"`
	Checks       map[string]bool `json:"checks"`
	Pass         bool            `json:"pass"`
	GeneratedAt  string          `json:"generated_at"`
}

var (
	stdio *mcpStdio
)

type mcpStdio struct {
	cmd  *exec.Cmd
	in   io.WriteCloser
	out  *json.Decoder
	next int
}

func startMCP(bin, server, tools, budget, intent string) (*mcpStdio, error) {
	cmd := exec.Command(bin, "-server", server, "-tools", tools, "-budget", budget, "-intent", intent)
	cmd.Stderr = os.Stderr
	in, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	return &mcpStdio{cmd: cmd, in: in, out: json.NewDecoder(out)}, nil
}

func (m *mcpStdio) send(v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	_, err = m.in.Write(append(b, '\n'))
	return err
}

func (m *mcpStdio) request(method string, params any) (json.RawMessage, error) {
	m.next++
	id := m.next
	msg := map[string]any{"jsonrpc": "2.0", "id": id, "method": method}
	if params != nil {
		msg["params"] = params
	}
	if err := m.send(msg); err != nil {
		return nil, err
	}
	for {
		var r struct {
			ID     json.RawMessage `json:"id"`
			Result json.RawMessage `json:"result"`
			Error  *struct {
				Code    int    `json:"code"`
				Message string `json:"message"`
			} `json:"error"`
		}
		if err := m.out.Decode(&r); err != nil {
			return nil, err
		}
		if string(r.ID) != fmt.Sprintf("%d", id) {
			continue
		}
		if r.Error != nil {
			return nil, fmt.Errorf("mcp error %d: %s", r.Error.Code, r.Error.Message)
		}
		return r.Result, nil
	}
}

func (m *mcpStdio) notify(method string) error {
	return m.send(map[string]any{"jsonrpc": "2.0", "method": method})
}

func (m *mcpStdio) close() {
	_ = m.in.Close()
	_ = m.cmd.Wait()
}

func callLLM(url, model string, msgs []chatMsg, tools []map[string]any) (llmResp, error) {
	reqBody := map[string]any{
		"model":       model,
		"messages":    msgs,
		"tools":       tools,
		"tool_choice": "auto",
		"temperature": 0,
		"max_tokens":  1024,
	}
	b, _ := json.Marshal(reqBody)
	var lastErr error
	for attempt := 0; attempt < 2; attempt++ {
		hc := &http.Client{Timeout: 180 * time.Second}
		resp, err := hc.Post(url, "application/json", bytes.NewReader(b))
		if err != nil {
			lastErr = err
			continue
		}
		body, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		if resp.StatusCode != 200 {
			lastErr = fmt.Errorf("llm http %d: %s", resp.StatusCode, truncate(string(body), 300))
			continue
		}
		var out llmResp
		if err := json.Unmarshal(body, &out); err != nil {
			lastErr = err
			continue
		}
		if len(out.Choices) == 0 {
			lastErr = fmt.Errorf("llm returned no choices: %s", truncate(string(body), 300))
			continue
		}
		return out, nil
	}
	return llmResp{}, lastErr
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "..."
}

func main() {
	mcpBin := flag.String("mcp", "bin/mcp", "MCP stdio server binary")
	server := flag.String("server", "127.0.0.1:50081", "dubbox server addr")
	toolsPath := flag.String("tools", "results/mcp-tools.json", "generated MCP tools JSON")
	budgetTok := flag.String("budget", "", "dubbox-budget token")
	intent := flag.String("intent", "agent-task-1", "dubbox-intent")
	llmURL := flag.String("llm", "http://192.0.2.10:8082/v1/chat/completions", "OpenAI-compatible chat completions URL")
	model := flag.String("model", "qwen4-35b-a3b-uncensored", "model name")
	prompt := flag.String("prompt", "", "user prompt")
	expect := flag.String("expect", "normal", "normal | budget")
	maxRounds := flag.Int("max-rounds", 10, "max LLM rounds")
	out := flag.String("out", "results/e4-result.json", "result JSON path")
	flag.Parse()

	res := Result{Prompt: *prompt, Expect: *expect, Model: *model, GeneratedAt: time.Now().Format(time.RFC3339), Checks: map[string]bool{}}
	stdio, err := startMCP(*mcpBin, *server, *toolsPath, *budgetTok, *intent)
	if err != nil {
		fatal(err)
	}
	defer stdio.close()

	// 1) MCP 握手 + tools/list
	initRes, err := stdio.request("initialize", map[string]any{
		"protocolVersion": "2025-06-18", "capabilities": map[string]any{},
		"clientInfo": map[string]any{"name": "e4-agent", "version": "0.1.0"},
	})
	if err != nil {
		fatal(err)
	}
	var initParsed struct {
		ProtocolVersion string `json:"protocolVersion"`
		ServerInfo      struct {
			Name string `json:"name"`
		} `json:"serverInfo"`
	}
	_ = json.Unmarshal(initRes, &initParsed)
	fmt.Fprintf(os.Stderr, "[agent] mcp initialized protocol=%s server=%s\n", initParsed.ProtocolVersion, initParsed.ServerInfo.Name)
	if err := stdio.notify("notifications/initialized"); err != nil {
		fatal(err)
	}
	listRaw, err := stdio.request("tools/list", map[string]any{})
	if err != nil {
		fatal(err)
	}
	var listParsed struct {
		Tools []mcpTool `json:"tools"`
	}
	if err := json.Unmarshal(listRaw, &listParsed); err != nil {
		fatal(err)
	}
	res.MCPToolCount = len(listParsed.Tools)
	openAITools := make([]map[string]any, 0, len(listParsed.Tools))
	for _, t := range listParsed.Tools {
		res.ToolNames = append(res.ToolNames, t.Name)
		openAITools = append(openAITools, map[string]any{
			"type": "function",
			"function": map[string]any{
				"name":        t.Name,
				"description": t.Description,
				"parameters":  t.InputSchema,
			},
		})
	}
	res.Checks["tools_generated_from_proto"] = len(listParsed.Tools) == 3
	descOK := true
	for _, t := range listParsed.Tools {
		if strings.TrimSpace(t.Description) == "" {
			descOK = false
		}
	}
	res.Checks["tool_descriptions_non_empty"] = descOK

	// 2) LLM ↔ MCP loop
	msgs := []chatMsg{
		{Role: "system", Content: "你是一个调用工具完成任务的助手。需要查询或操作订单时，必须调用提供的工具，不要编造数据。如果工具返回错误，请把错误码与原因如实告诉用户，不要继续无效重试。"},
		{Role: "user", Content: *prompt},
	}
	rounds := 0
	finalAnswer := ""
	for round := 1; round <= *maxRounds; round++ {
		rounds = round
		resp, err := callLLM(*llmURL, *model, msgs, openAITools)
		if err != nil {
			fatal(fmt.Errorf("llm round %d: %w", round, err))
		}
		msg := resp.Choices[0].Message
		msg.Role = "assistant"
		msgs = append(msgs, msg)
		if len(msg.ToolCalls) == 0 {
			finalAnswer = msg.Content
			break
		}
		for _, tc := range msg.ToolCalls {
			args := json.RawMessage(tc.Function.Arguments)
			if len(args) == 0 || !json.Valid(args) {
				args = json.RawMessage("{}")
			}
			t0 := time.Now()
			raw, err := stdio.request("tools/call", map[string]any{"name": tc.Function.Name, "arguments": args})
			if err != nil {
				fatal(fmt.Errorf("mcp tools/call %s: %w", tc.Function.Name, err))
			}
			var cr mcpCallResult
			if err := json.Unmarshal(raw, &cr); err != nil {
				fatal(err)
			}
			text := ""
			if len(cr.Content) > 0 {
				text = cr.Content[0].Text
			}
			// 解析预算错误
			if cr.IsError && strings.Contains(text, "DUBBOX_BUDGET_EXHAUSTED") {
				var be map[string]any
				if err := json.Unmarshal([]byte(text), &be); err == nil && res.BudgetError == nil {
					res.BudgetError = be
				}
			}
			res.Steps = append(res.Steps, Step{
				Round: round, Tool: tc.Function.Name, Arguments: args, IsError: cr.IsError,
				Result: text, ElapsedMs: time.Since(t0).Milliseconds(),
			})
			msgs = append(msgs, chatMsg{Role: "tool", ToolCallID: tc.ID, Content: text})
		}
		// 如果最后一条 assistant 同时给出了 content，也记录下来
		if msg.Content != "" {
			finalAnswer = msg.Content
		}
	}
	res.Rounds = rounds
	res.FinalAnswer = finalAnswer
	res.Messages = msgs

	// 3) 判定
	okCalls, errCalls := 0, 0
	for _, s := range res.Steps {
		if s.IsError {
			errCalls++
		} else {
			okCalls++
		}
	}
	switch *expect {
	case "normal":
		res.Checks["tool_called"] = okCalls >= 1 && errCalls == 0
		res.Checks["answer_grounded_in_tool_result"] = strings.Contains(finalAnswer, "PAID")
		res.Checks["no_fabrication"] = finalAnswer != "" && !strings.Contains(finalAnswer, "NOT_FOUND")
	case "budget":
		res.Checks["three_calls_allowed"] = okCalls == 3
		res.Checks["budget_exhausted_returned"] = res.BudgetError != nil
		if res.BudgetError != nil {
			code, _ := res.BudgetError["code"].(string)
			res.Checks["error_is_machine_readable"] = code == "DUBBOX_BUDGET_EXHAUSTED" && res.BudgetError["details"] != nil && res.BudgetError["fix_hint"] != nil
			if det, ok := res.BudgetError["details"].(map[string]any); ok {
				res.Checks["details_have_scope_limit_retry"] = fmt.Sprint(det["scope"]) == "calls" && fmt.Sprint(det["limit"]) == "3" && det["retry_after_ms"] != nil
			}
		}
		low := strings.ToLower(finalAnswer)
		kw := false
		for _, k := range []string{"预算", "budget", "limit", "限制", "额度", "quota", "exhausted", "次数"} {
			if strings.Contains(low, k) {
				kw = true
				break
			}
		}
		res.Checks["model_mentions_budget_limit"] = kw && (strings.Contains(low, "3") || strings.Contains(finalAnswer, "三"))
		res.Checks["model_stopped_calling_tools"] = finalAnswer != "" && rounds <= *maxRounds
	}
	res.Pass = true
	for _, v := range res.Checks {
		if !v {
			res.Pass = false
		}
	}
	outB, _ := json.MarshalIndent(res, "", "  ")
	if err := os.WriteFile(*out, outB, 0o644); err != nil {
		fatal(err)
	}
	one, _ := json.Marshal(map[string]any{
		"pass": res.Pass, "checks": res.Checks, "rounds": res.Rounds,
		"ok_calls": okCalls, "err_calls": errCalls,
		"final_answer": truncate(finalAnswer, 400),
	})
	fmt.Println(string(one))
	if !res.Pass {
		os.Exit(1)
	}
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "[agent] fatal:", err)
	os.Exit(1)
}
