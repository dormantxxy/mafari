// Package libbox：mafari 内置代理内核外壳（裁剪版）。
//
// 与全量 sing-box 的区别：这里只注册浏览器实际需要的协议与 DNS transport，
// 让 Go linker 把 tun / wireguard / quic / clash-api / 各种 endpoint 全部剔掉，
// 最终 libgojni.so 从 ~56MB 降到 10MB 量级。
//
// 安全约束：只允许 loopback 上的 mixed/http/socks 入站，禁止 tun/redirect/tproxy。
package libbox

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter/certificate"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/adapter/inbound"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/adapter/service"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	dnsLocal "github.com/sagernet/sing-box/dns/transport/local"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/direct"
	"github.com/sagernet/sing-box/protocol/mixed"
	"github.com/sagernet/sing-box/protocol/shadowsocks"
	"github.com/sagernet/sing-box/protocol/trojan"
	"github.com/sagernet/sing-box/protocol/vless"
	"github.com/sagernet/sing-box/protocol/vmess"
)

const coreVersion = "1.14.9-slim"

var (
	startMu  sync.Mutex
	instance *box.Box
	cancelFn context.CancelFunc

	logMu  sync.Mutex
	logBuf []string
)

type platformWriter struct{}

func (platformWriter) WriteMessage(level log.Level, message string) {
	pushLog(message)
}

func pushLog(message string) {
	logMu.Lock()
	defer logMu.Unlock()
	logBuf = append(logBuf, message)
	if len(logBuf) > 800 {
		logBuf = append([]string(nil), logBuf[len(logBuf)-800:]...)
	}
}

// slimContext 只注册浏览器链路需要的组件，是 so 体积裁剪的关键。
func slimContext(ctx context.Context) context.Context {
	in := inbound.NewRegistry()
	mixed.RegisterInbound(in)

	out := outbound.NewRegistry()
	direct.RegisterOutbound(out)
	shadowsocks.RegisterOutbound(out)
	vmess.RegisterOutbound(out)
	vless.RegisterOutbound(out)
	trojan.RegisterOutbound(out)

	dnsReg := dns.NewTransportRegistry()
	dnsLocal.RegisterTransport(dnsReg)
	transport.RegisterUDP(dnsReg)
	transport.RegisterTCP(dnsReg)

	return box.Context(
		ctx,
		in,
		out,
		endpoint.NewRegistry(),
		dnsReg,
		service.NewRegistry(),
		certificate.NewRegistry(),
	)
}

func Version() string { return coreVersion }

func PollLogs() string {
	logMu.Lock()
	defer logMu.Unlock()
	if len(logBuf) == 0 {
		return ""
	}
	out := strings.Join(logBuf, "\n")
	logBuf = logBuf[:0]
	return out
}

func validateConfig(content string) error {
	var probe struct {
		Inbounds []struct {
			Type   string `json:"type"`
			Listen string `json:"listen"`
		} `json:"inbounds"`
	}
	if err := json.Unmarshal([]byte(content), &probe); err != nil {
		return errors.New("invalid config json: " + err.Error())
	}
	if len(probe.Inbounds) == 0 {
		return errors.New("config requires at least one inbound")
	}
	for _, in := range probe.Inbounds {
		switch in.Type {
		case "mixed", "http", "socks":
		default:
			return errors.New("inbound type not allowed in browser-only mode: " + in.Type)
		}
		if in.Listen != "127.0.0.1" && in.Listen != "::1" && in.Listen != "localhost" {
			return errors.New("inbound must listen on loopback, got: " + in.Listen)
		}
	}
	return nil
}

// Start 启动内核（启动前校验入站，结构上不可能变成系统 VPN）。
func Start(configContent string) error {
	startMu.Lock()
	defer startMu.Unlock()
	if instance != nil {
		return errors.New("core already running")
	}
	if err := validateConfig(configContent); err != nil {
		return err
	}
	base := context.Background()
	ctx := slimContext(base)
	var opts option.Options
	if err := opts.UnmarshalJSONContext(ctx, []byte(configContent)); err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(ctx)
	inst, err := box.New(box.Options{
		Options:           opts,
		Context:           ctx,
		PlatformLogWriter: platformWriter{},
	})
	if err != nil {
		cancel()
		return err
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		cancel()
		return err
	}
	instance = inst
	cancelFn = cancel
	pushLog("slim core started: " + coreVersion)
	return nil
}

func Stop() {
	startMu.Lock()
	defer startMu.Unlock()
	if instance == nil {
		return
	}
	_ = instance.Close()
	instance = nil
	if cancelFn != nil {
		cancelFn()
		cancelFn = nil
	}
	pushLog("core stopped")
}

func IsRunning() bool {
	startMu.Lock()
	defer startMu.Unlock()
	return instance != nil
}