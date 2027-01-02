package tcpim

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"time"
)

const defaultTLSDialTimeout = 10 * time.Second

// NewTLSDialer 返回强制校验证书链与主机名的 TLS 拨号器。
// 握手失败时立即关闭底层连接并返回错误，避免写入任何业务帧或 AUTH 帧。
func NewTLSDialer(cfg *tls.Config) DialFunc {
	return func(ctx context.Context, network, address string) (net.Conn, error) {
		var tlsCfg *tls.Config
		if cfg != nil {
			tlsCfg = cfg.Clone()
		} else {
			tlsCfg = &tls.Config{}
		}
		// 强制校验证书链与主机名，防止误配置跳过校验。
		tlsCfg.InsecureSkipVerify = false
		if tlsCfg.MinVersion < tls.VersionTLS12 {
			tlsCfg.MinVersion = tls.VersionTLS12
		}
		if tlsCfg.ServerName == "" {
			host, _, err := net.SplitHostPort(address)
			if err != nil {
				return nil, fmt.Errorf("tcpim: invalid tls address %q: %w", address, err)
			}
			if host == "" {
				return nil, errors.New("tcpim: tls server host is empty")
			}
			tlsCfg.ServerName = host
		}

		dialer := &tls.Dialer{
			NetDialer: &net.Dialer{Timeout: defaultTLSDialTimeout},
			Config:    tlsCfg,
		}
		conn, err := dialer.DialContext(ctx, network, address)
		if err != nil {
			return nil, fmt.Errorf("tcpim: tls dial failed: %w", err)
		}
		return conn, nil
	}
}
