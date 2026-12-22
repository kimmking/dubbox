package envelope

import "context"

type ctxKey struct{}

// WithContext 把已校验的信封放入 context。
func WithContext(ctx context.Context, env *Envelope) context.Context {
	return context.WithValue(ctx, ctxKey{}, env)
}

// FromContext 读取信封；未经过校验的请求不会有值。
func FromContext(ctx context.Context) (*Envelope, bool) {
	env, ok := ctx.Value(ctxKey{}).(*Envelope)
	return env, ok
}
