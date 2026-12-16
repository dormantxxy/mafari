// Package libbox 是 COUI Browser 的代理核心外壳。
//
// 设计约束（与订阅节点无关的硬约束）：
//   - 只允许 loopback 上的 mixed / http / socks 入站，禁止 tun / redirect / tproxy，
//     即内核永远不能变成系统级 VPN，也不会触碰系统路由表。
//   - 浏览器进程内的 WebView 与 OkHttp 通过 HTTP 代理指向该 loopback 端口，
//     所以只有本 App 的流量进入代理链路。
//
// 协议实现来自 github.com/sagernet/sing-box（我们自己裁剪注册表并自己构建 AAR），
// Android 侧的全部逻辑（订阅解析、节点管理、选择、启动、健康检查）由本项目自研。
package libbox

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/include"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

// coreVersion 与 core/go.mod 中锁定的上游版本一致，便于日志与崩溃追踪。
const coreVersion = "1.14.9"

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

// Version 返回内核版本号。
func Version() string { return coreVersion }

// PollLogs 取走并清空日志缓冲（Kotlin 侧定时轮询，避免回调跨 gomobile 边界）。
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

// validateConfig 在启动前拦截任何非浏览器模式的配置。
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
		if !isLoopback(in.Listen) {
			return errors.New("inbound must listen on loopback, got: " + in.Listen)
		}
	}
	return nil
}

func isLoopback(listen string) bool {
	switch listen {
	case "127.0.0.1", "::1", "localhost":
		return true
	}
	return false
}

// Start 以阻塞方式启动内核；返回 nil 表示 mixed 入站已就绪。
func Start(configContent string) error {
	startMu.Lock()
	defer startMu.Unlock()
	if instance != nil {
		return errors.New("core already running")
	}
	if err := validateConfig(configContent); err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(context.Background())
	ctx = include.Context(ctx)
	var opts option.Options
	if err := opts.UnmarshalJSONContext(ctx, []byte(configContent)); err != nil {
		cancel()
		return err
	}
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
	pushLog("core started: sing-box " + coreVersion)
	return nil
}

// Stop 关闭内核并释放资源，可重复调用。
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

// IsRunning 返回内核是否处于运行状态。
func IsRunning() bool {
	startMu.Lock()
	defer startMu.Unlock()
	return instance != nil
}