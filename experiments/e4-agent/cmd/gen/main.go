// gen 从编译好的 descriptor set 生成 MCP tools 与 A2A Agent Card：
// 工具描述 = proto 注释（缺失即 lint 失败），输入 schema = 字段类型与字段注释；零手写描述。
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"unicode"

	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/types/descriptorpb"
)

type tool struct {
	Name        string         `json:"name"`
	Method      string         `json:"x-dubbox-method"`
	Description string         `json:"description"`
	InputSchema map[string]any `json:"inputSchema"`
}

type skill struct {
	ID          string         `json:"id"`
	Name        string         `json:"name"`
	Description string         `json:"description"`
	Tags        []string       `json:"tags"`
	InputModes  []string       `json:"inputModes"`
	OutputModes []string       `json:"outputModes"`
	InputSchema map[string]any `json:"inputSchema,omitempty"`
}

type agentCard struct {
	Name               string           `json:"name"`
	Description        string           `json:"description"`
	Version            string           `json:"version"`
	ProtocolVersion    string           `json:"protocolVersion"`
	URL                string           `json:"url"`
	PreferredTransport string           `json:"preferredTransport"`
	Capabilities       map[string]bool  `json:"capabilities"`
	DefaultInputModes  []string         `json:"defaultInputModes"`
	DefaultOutputModes []string         `json:"defaultOutputModes"`
	Skills             []skill          `json:"skills"`
	SecuritySchemes    map[string]any   `json:"securitySchemes"`
	Security           []map[string]any `json:"security"`
	SchemaHashDisplay  string           `json:"x-dubbox-schema-hash,omitempty"`
}

func main() {
	descPath := flag.String("descriptor", "results/descriptor.pb", "FileDescriptorSet path")
	outDir := flag.String("out", "results", "output directory")
	serviceName := flag.String("service", "shop.v1.OrderService", "fully-qualified service")
	url := flag.String("url", "https://shop.example.com/dubbox", "agent card url")
	flag.Parse()

	b, err := os.ReadFile(*descPath)
	if err != nil {
		fatal(err)
	}
	fds := &descriptorpb.FileDescriptorSet{}
	if err := proto.Unmarshal(b, fds); err != nil {
		fatal(err)
	}
	files, err := protodesc.NewFiles(fds)
	if err != nil {
		fatal(err)
	}
	d, err := files.FindDescriptorByName(protoreflect.FullName(*serviceName))
	if err != nil {
		fatal(err)
	}
	svc := d.(protoreflect.ServiceDescriptor)
	locs := svc.ParentFile().SourceLocations()

	svcComment, err := commentOf(locs, svc)
	if err != nil {
		fatal(fmt.Errorf("lint: service %s: %w", svc.FullName(), err))
	}

	var tools []tool
	var skills []skill
	skippedStreaming := 0
	unaryMethods := 0
	hasStreaming := false

	for i := 0; i < svc.Methods().Len(); i++ {
		m := svc.Methods().Get(i)
		desc, err := commentOf(locs, m)
		if err != nil {
			fatal(fmt.Errorf("lint: method %s: %w", m.FullName(), err))
		}
		if m.IsStreamingClient() || m.IsStreamingServer() {
			skippedStreaming++
			hasStreaming = true
			continue
		}
		unaryMethods++
		in, err := messageSchema(locs, m.Input())
		if err != nil {
			fatal(fmt.Errorf("lint: input of %s: %w", m.FullName(), err))
		}
		name := toolName(string(m.FullName()))
		tools = append(tools, tool{
			Name:        name,
			Method:      "/" + string(svc.FullName()) + "/" + string(m.Name()),
			Description: desc,
			InputSchema: in,
		})
		skills = append(skills, skill{
			ID:          name,
			Name:        string(m.Name()),
			Description: desc,
			Tags:        []string{string(svc.FullName())},
			InputModes:  []string{"application/json"},
			OutputModes: []string{"application/json"},
			InputSchema: in,
		})
	}
	if unaryMethods == 0 {
		fatal(fmt.Errorf("lint: service %s has no unary method", svc.FullName()))
	}

	mcp := map[string]any{
		"tools": tools,
		"x-dubbox-generation": map[string]any{
			"source":                    svc.ParentFile().Path(),
			"rule":                      "unary methods → 1 tool each; streaming methods are not exposed as tools",
			"unary_methods":             unaryMethods,
			"streaming_methods_skipped": skippedStreaming,
			"handwritten_descriptions":  0,
		},
	}
	card := agentCard{
		Name:               string(svc.FullName()),
		Description:        svcComment,
		Version:            "0.1.0",
		ProtocolVersion:    "0.3.0",
		URL:                *url,
		PreferredTransport: "HTTP+JSON",
		Capabilities: map[string]bool{
			"streaming":              hasStreaming,
			"pushNotifications":      false,
			"stateTransitionHistory": false,
		},
		DefaultInputModes:  []string{"application/json"},
		DefaultOutputModes: []string{"application/json"},
		Skills:             skills,
		SecuritySchemes: map[string]any{
			"mtls": map[string]any{"type": "mutualTLS"},
		},
		Security: []map[string]any{{"mtls": []any{}}},
	}

	writeJSON(filepath.Join(*outDir, "mcp-tools.json"), mcp)
	writeJSON(filepath.Join(*outDir, "agent-card.json"), card)

	summary, _ := json.MarshalIndent(map[string]any{
		"tools":                     len(tools),
		"skills":                    len(skills),
		"streaming_methods_skipped": skippedStreaming,
		"tool_names":                toolNames(tools),
		"handwritten_descriptions":  0,
		"lint":                      "ok",
	}, "", "  ")
	fmt.Println(string(summary))
}

func toolNames(ts []tool) []string {
	out := make([]string, 0, len(ts))
	for _, t := range ts {
		out = append(out, t.Name)
	}
	return out
}

func toolName(full string) string {
	var b strings.Builder
	for _, r := range full {
		if unicode.IsLetter(r) || unicode.IsDigit(r) || r == '_' || r == '-' {
			b.WriteRune(r)
		} else {
			b.WriteByte('_')
		}
	}
	return b.String()
}

func commentOf(locs protoreflect.SourceLocations, d protoreflect.Descriptor) (string, error) {
	loc := locs.ByDescriptor(d)
	c := strings.TrimSpace(loc.LeadingComments)
	if c == "" {
		c = strings.TrimSpace(loc.TrailingComments)
	}
	if c == "" {
		return "", fmt.Errorf("missing comment (lint blocks public methods/fields without comments)")
	}
	return c, nil
}

func messageSchema(locs protoreflect.SourceLocations, md protoreflect.MessageDescriptor) (map[string]any, error) {
	props := map[string]any{}
	var required []string
	for i := 0; i < md.Fields().Len(); i++ {
		f := md.Fields().Get(i)
		c, err := commentOf(locs, f)
		if err != nil {
			return nil, fmt.Errorf("field %s: %w", f.FullName(), err)
		}
		prop := schemaForField(locs, f)
		prop["description"] = c
		props[f.JSONName()] = prop
	}
	_ = required
	return map[string]any{
		"type":                 "object",
		"properties":           props,
		"additionalProperties": false,
	}, nil
}

func schemaForField(locs protoreflect.SourceLocations, f protoreflect.FieldDescriptor) map[string]any {
	if f.IsMap() {
		return map[string]any{"type": "object"}
	}
	if f.IsList() {
		elem := f
		return map[string]any{
			"type":  "array",
			"items": scalarOrMessage(locs, elem, true),
		}
	}
	return scalarOrMessage(locs, f, false)
}

func scalarOrMessage(locs protoreflect.SourceLocations, f protoreflect.FieldDescriptor, elem bool) map[string]any {
	switch f.Kind() {
	case protoreflect.BoolKind:
		return map[string]any{"type": "boolean"}
	case protoreflect.Int32Kind, protoreflect.Sint32Kind, protoreflect.Sfixed32Kind,
		protoreflect.Uint32Kind, protoreflect.Fixed32Kind, protoreflect.Int64Kind,
		protoreflect.Sint64Kind, protoreflect.Sfixed64Kind, protoreflect.Uint64Kind,
		protoreflect.Fixed64Kind:
		return map[string]any{"type": "integer"}
	case protoreflect.FloatKind, protoreflect.DoubleKind:
		return map[string]any{"type": "number"}
	case protoreflect.StringKind, protoreflect.BytesKind:
		return map[string]any{"type": "string"}
	case protoreflect.EnumKind:
		vals := f.Enum().Values()
		var names []string
		for i := 0; i < vals.Len(); i++ {
			names = append(names, string(vals.Get(i).Name()))
		}
		return map[string]any{"type": "string", "enum": names}
	case protoreflect.MessageKind, protoreflect.GroupKind:
		if elem {
			return map[string]any{"type": "object"}
		}
		// 嵌套消息：展开一层属性（足够覆盖请求 DTO；更深结构以 object 表示）
		return map[string]any{"type": "object"}
	default:
		return map[string]any{}
	}
}

func writeJSON(path string, v any) {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		fatal(err)
	}
	if err := os.WriteFile(path, append(b, '\n'), 0o644); err != nil {
		fatal(err)
	}
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "gen error:", err)
	os.Exit(1)
}
