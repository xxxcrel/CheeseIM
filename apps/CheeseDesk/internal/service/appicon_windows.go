//go:build windows

package service

import (
	"unsafe"

	"golang.org/x/sys/windows"
)

var (
	user32DLL                    = windows.NewLazySystemDLL("user32.dll")
	procCreateIconFromResourceEx = user32DLL.NewProc("CreateIconFromResourceEx")
	procSendMessageW             = user32DLL.NewProc("SendMessageW")
	procDestroyIcon              = user32DLL.NewProc("DestroyIcon")
)

const (
	wmSetIcon = 0x0080
	iconSmall = 0
	iconBig   = 1
	iconVer   = 0x00030000
)

// applyWindowIconWindows 在 Windows 运行期经 WM_SETICON 同步窗口标题栏与任务栏图标，返回旧句柄清理函数。
func applyWindowIconWindows(hwnd unsafe.Pointer, bigPNG, smallPNG []byte) func() {
	if hwnd == nil || len(bigPNG) == 0 {
		return nil
	}
	bigHandle := createPNGIcon(bigPNG, 256, 256)
	smallHandle := createPNGIcon(smallPNG, 32, 32)
	if bigHandle == 0 && smallHandle == 0 {
		return nil
	}
	if bigHandle != 0 {
		_, _, _ = procSendMessageW.Call(uintptr(hwnd), wmSetIcon, iconBig, bigHandle)
	}
	if smallHandle != 0 {
		_, _, _ = procSendMessageW.Call(uintptr(hwnd), wmSetIcon, iconSmall, smallHandle)
	} else if bigHandle != 0 {
		_, _, _ = procSendMessageW.Call(uintptr(hwnd), wmSetIcon, iconSmall, bigHandle)
	}
	return func() {
		if bigHandle != 0 {
			_, _, _ = procDestroyIcon.Call(bigHandle)
		}
		if smallHandle != 0 {
			_, _, _ = procDestroyIcon.Call(smallHandle)
		}
	}
}

func createPNGIcon(pngBytes []byte, width, height int) uintptr {
	if len(pngBytes) == 0 {
		return 0
	}
	handle, _, _ := procCreateIconFromResourceEx.Call(
		uintptr(unsafe.Pointer(&pngBytes[0])),
		uintptr(len(pngBytes)),
		1, // fIcon = TRUE
		iconVer,
		uintptr(width),
		uintptr(height),
		0,
	)
	return handle
}
