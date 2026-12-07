package ui

import (
	"strconv"
	"strings"
	"time"
)

const debugLogMaxLines = 200

// DebugLogModel 维护有界环形事件日志缓冲区，同时支撑 [4] Logs 全屏视图与 Ctrl+D 侧边抽屉。
type DebugLogModel struct {
	buf      []debugLogEntry
	capacity int
	size     int
	readIdx  int
	writeIdx int
	enabled  bool
	width    int
	height   int
}

type debugLogEntry struct {
	time    string
	message string
	kind    debugLogKind
}

type debugLogKind int

const (
	debugLogKindInfo debugLogKind = iota
	debugLogKindSend
	debugLogKindRecv
	debugLogKindError
)

func NewDebugLogModel() *DebugLogModel {
	return &DebugLogModel{
		buf:      make([]debugLogEntry, debugLogMaxLines),
		capacity: debugLogMaxLines,
		enabled:  false,
	}
}

func (m *DebugLogModel) appendLog(entry debugLogEntry) {
	m.buf[m.writeIdx] = entry
	m.writeIdx = (m.writeIdx + 1) % m.capacity
	if m.size < m.capacity {
		m.size++
	} else {
		m.readIdx = (m.readIdx + 1) % m.capacity
	}
}

func (m DebugLogModel) getLogs() []debugLogEntry {
	if m.size == 0 {
		return nil
	}
	logs := make([]debugLogEntry, m.size)
	for i := 0; i < m.size; i++ {
		logs[i] = m.buf[(m.readIdx+i)%m.capacity]
	}
	return logs
}

func (m *DebugLogModel) SetSize(width, height int) {
	m.width = width
	m.height = height
}

func (m *DebugLogModel) Toggle() {
	m.enabled = !m.enabled
}

func (m *DebugLogModel) IsEnabled() bool {
	return m.enabled
}

func (m *DebugLogModel) SetEnabled(enabled bool) {
	m.enabled = enabled
}

func (m *DebugLogModel) AppendSend(conversationID, userID, requestID, content string) {
	m.appendLog(debugLogEntry{
		time:    time.Now().Format("15:04:05.000"),
		message: formatSendLog(conversationID, content),
		kind:    debugLogKindSend,
	})
}

func (m *DebugLogModel) AppendRecv(conversationID, senderID, senderName, content, clientMsgID, serverMsgID string, seq int64) {
	m.appendLog(debugLogEntry{
		time:    time.Now().Format("15:04:05.000"),
		message: formatRecvLog(senderID, content, seq),
		kind:    debugLogKindRecv,
	})
}

func (m *DebugLogModel) AppendInfo(message string) {
	m.appendLog(debugLogEntry{
		time:    time.Now().Format("15:04:05.000"),
		message: message,
		kind:    debugLogKindInfo,
	})
}

func (m *DebugLogModel) AppendError(message string) {
	m.appendLog(debugLogEntry{
		time:    time.Now().Format("15:04:05.000"),
		message: message,
		kind:    debugLogKindError,
	})
}

func (m *DebugLogModel) AppendHistory(conversationID string, messageCount int, lastSenderID string, lastSeq int64) {
	m.appendLog(debugLogEntry{
		time:    time.Now().Format("15:04:05.000"),
		message: formatHistoryLog(conversationID, messageCount, lastSeq),
		kind:    debugLogKindInfo,
	})
}

// RenderLines 将最近可见日志渲染为行切片，供 [4] Logs 与侧边抽屉复用。
func (m DebugLogModel) RenderLines(theme Theme, width, height int, emptyText string) []string {
	logs := m.getLogs()
	if len(logs) == 0 {
		return []string{theme.hintStyle().Render(emptyText)}
	}
	visible := height
	if visible <= 0 {
		visible = 10
	}
	start := 0
	if len(logs) > visible {
		start = len(logs) - visible
	}
	maxMsgLen := width - 14
	if maxMsgLen < 12 {
		maxMsgLen = 12
	}
	lines := make([]string, 0, len(logs)-start)
	for i := start; i < len(logs); i++ {
		entry := logs[i]
		style := theme.debugInfoStyle()
		switch entry.kind {
		case debugLogKindSend:
			style = theme.debugSendStyle()
		case debugLogKindRecv:
			style = theme.debugRecvStyle()
		case debugLogKindError:
			style = theme.debugErrorStyle()
		}
		ts := theme.subtleStyle().Render(entry.time)
		lines = append(lines, ts+" "+style.Render(truncateRunes(entry.message, maxMsgLen)))
	}
	return lines
}

// ViewWithHeight 渲染右侧紧凑日志抽屉（Ctrl+D 开关）。
func (m DebugLogModel) ViewWithHeight(theme Theme, targetHeight int) string {
	if !m.enabled {
		return ""
	}
	width := m.width
	if width <= 0 {
		width = 44
	}
	height := targetHeight
	if height <= 0 {
		height = m.height
	}
	if height <= 0 {
		height = 20
	}
	innerW := max(20, width-4)
	header := theme.debugHeaderStyle().Render("EVENT LOG")
	rule := theme.dividerStyle().Render(strings.Repeat("─", innerW))
	bodyLines := m.RenderLines(theme, innerW, max(1, height-4), "no events")
	lines := append([]string{header, rule}, bodyLines...)
	return theme.paneStyle(false).Width(width).Height(height).Render(padLines(lines, max(1, height-2)))
}

func formatSendLog(conversationID, content string) string {
	return "SEND " + conversationID + " " + truncateRunes(content, 40)
}

func formatRecvLog(senderID, content string, seq int64) string {
	return "RECV " + senderID + " #" + strconv.FormatInt(seq, 10) + " " + truncateRunes(content, 36)
}

func formatHistoryLog(conversationID string, messageCount int, lastSeq int64) string {
	return "HIST " + conversationID + " (" + strconv.Itoa(messageCount) + " msgs, seq=" + strconv.FormatInt(lastSeq, 10) + ")"
}

func truncateRunes(s string, maxLen int) string {
	runes := []rune(s)
	if len(runes) <= maxLen {
		return s
	}
	if maxLen <= 1 {
		return "…"
	}
	return string(runes[:maxLen-1]) + "…"
}
