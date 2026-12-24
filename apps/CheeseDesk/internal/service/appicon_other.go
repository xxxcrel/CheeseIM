//go:build !windows

package service

import "unsafe"

// applyWindowIconWindows 非 Windows 平台占位实现（macOS 直接走 Wails app.SetIcon）。
func applyWindowIconWindows(_ unsafe.Pointer, _, _ []byte) func() {
	return nil
}
