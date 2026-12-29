package main

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"strings"
)

// 与 server/services/postoffice/.../TcpEnvelopeCodecSupport.java 严格对齐。
const (
	TCPMagic         = uint16(0xCEEE)
	TCPVersion       = byte(0x01)
	TCPHeaderLength  = 32
	TCPMaxDataLength = 64 * 1024

	MsgConnectSuccess byte = 2
	MsgAuthReq        byte = 10
	MsgAuthSuccess    byte = 11
	MsgHeartbeatReq   byte = 20
	MsgHeartbeatResp  byte = 21
	MsgSendMsgReq     byte = 30
	MsgSendMsgResp    byte = 31
	MsgRecvMsgNotify  byte = 32
	MsgReadMsgReq     byte = 33
	MsgRevokeMsgReq   byte = 34
	MsgRevokeNotify   byte = 35
	MsgReadNotify     byte = 36
	MsgTypingReq      byte = 37
	MsgTypingNotify   byte = 38
	MsgDeliveryAckReq byte = 39
	MsgDeliveryNotify byte = 40
	MsgForceLogout    byte = 42
	MsgErrorResp      byte = 90

	ContentTypeText        = 101
	ContentTypeSeqNudge    = 7003
	ChatTypeSingle         = 1
	ChatTypeGroup          = 2
	ChatTypeNotification   = 3
	ChatSendBrokerAccepted = 1

	GroupTypeNormal = 2
	GroupTypeSuper  = 3

	// 与 PlatformType.java 严格对齐（不同平台大类可多端同时在线不被 SAME_TERMINAL_KICK 踢下线）。
	PlatformIOS     = 1
	PlatformAndroid = 2
	PlatformWindows = 3
	PlatformOSX     = 4
	PlatformWeb     = 5
	PlatformMiniWeb = 6
	PlatformLinux   = 7
	PlatformCLI     = 8
)

var (
	ErrInvalidMagic     = errors.New("invalid tcp frame magic")
	ErrInvalidVersion   = errors.New("unsupported tcp frame version")
	ErrFrameTooLarge    = errors.New("tcp frame payload exceeds max length")
	ErrRequestIDTooLong = errors.New("tcp frame request id exceeds 16 bytes")
	ErrInvalidProtobuf  = errors.New("invalid protobuf payload")
)

// TCPFrame 表示 CheeseIM TCP 网关 32 字节头 + Protobuf 消息体帧。
type TCPFrame struct {
	Version   byte
	MsgType   byte
	RequestID string
	Timestamp int64
	Payload   []byte
}

// EncodeTCPFrame 编码 TCP 协议帧；requestID 不得超过 16 字节。
func EncodeTCPFrame(msgType byte, requestID string, timestampMs int64, payload []byte) ([]byte, error) {
	if len(requestID) > 16 {
		return nil, ErrRequestIDTooLong
	}
	if len(payload) > TCPMaxDataLength {
		return nil, ErrFrameTooLarge
	}
	buf := make([]byte, TCPHeaderLength+len(payload))
	binary.BigEndian.PutUint16(buf[0:2], TCPMagic)
	buf[2] = TCPVersion
	buf[3] = msgType
	binary.BigEndian.PutUint32(buf[4:8], uint32(len(payload)))
	copy(buf[8:24], requestID)
	binary.BigEndian.PutUint64(buf[24:32], uint64(timestampMs))
	copy(buf[32:], payload)
	return buf, nil
}

// ReadTCPFrame 从流中读取一帧完整 TCP 数据。
func ReadTCPFrame(r io.Reader) (TCPFrame, error) {
	var header [TCPHeaderLength]byte
	if _, err := io.ReadFull(r, header[:]); err != nil {
		return TCPFrame{}, err
	}
	magic := binary.BigEndian.Uint16(header[0:2])
	if magic != TCPMagic {
		return TCPFrame{}, fmt.Errorf("%w: 0x%04x", ErrInvalidMagic, magic)
	}
	version := header[2]
	if version != TCPVersion {
		return TCPFrame{}, fmt.Errorf("%w: %d", ErrInvalidVersion, version)
	}
	msgType := header[3]
	dataLen := int(binary.BigEndian.Uint32(header[4:8]))
	if dataLen < 0 || dataLen > TCPMaxDataLength {
		return TCPFrame{}, fmt.Errorf("%w: %d", ErrFrameTooLarge, dataLen)
	}
	reqID := strings.TrimRight(string(header[8:24]), "\x00 ")
	ts := int64(binary.BigEndian.Uint64(header[24:32]))

	var payload []byte
	if dataLen > 0 {
		payload = make([]byte, dataLen)
		if _, err := io.ReadFull(r, payload); err != nil {
			if errors.Is(err, io.EOF) {
				return TCPFrame{}, io.ErrUnexpectedEOF
			}
			return TCPFrame{}, err
		}
	}
	return TCPFrame{
		Version:   version,
		MsgType:   msgType,
		RequestID: reqID,
		Timestamp: ts,
		Payload:   payload,
	}, nil
}

// PrivateConversationID 与服务端 ConversationIdUtil 单聊 canonical 规则一致（s:<min>:<max>）。
func PrivateConversationID(a, b string) string {
	if a < b {
		return "s:" + a + ":" + b
	}
	return "s:" + b + ":" + a
}

// GroupConversationID 与服务端 ConversationIdUtil 群聊 canonical 规则一致（g:<groupId>）。
func GroupConversationID(groupID string) string {
	return "g:" + groupID
}

// ---- Protobuf 轻量 wire 编码（严格对齐 message_protocol.proto 字段号） ----

func appendTag(dst []byte, fieldNum uint64, wireType uint64) []byte {
	return binary.AppendUvarint(dst, (fieldNum<<3)|wireType)
}

func appendStringField(dst []byte, fieldNum uint64, val string) []byte {
	if val == "" {
		return dst
	}
	dst = appendTag(dst, fieldNum, 2)
	dst = binary.AppendUvarint(dst, uint64(len(val)))
	return append(dst, val...)
}

func appendBytesField(dst []byte, fieldNum uint64, val []byte) []byte {
	if len(val) == 0 {
		return dst
	}
	dst = appendTag(dst, fieldNum, 2)
	dst = binary.AppendUvarint(dst, uint64(len(val)))
	return append(dst, val...)
}

func appendInt64Field(dst []byte, fieldNum uint64, val int64) []byte {
	if val == 0 {
		return dst
	}
	dst = appendTag(dst, fieldNum, 0)
	return binary.AppendUvarint(dst, uint64(val))
}

// EncodeAuthRequest 编码 ProtoAuthRequest（field 1 = token）。
func EncodeAuthRequest(token string) []byte {
	buf := make([]byte, 0, len(token)+8)
	return appendStringField(buf, 1, token)
}

// EncodeSingleChatMessage 编码单聊 ProtoMessage。
func EncodeSingleChatMessage(clientMsgID, receiverID string, content []byte, sendTimeMs int64) []byte {
	buf := make([]byte, 0, len(clientMsgID)+len(receiverID)+len(content)+32)
	buf = appendStringField(buf, 1, clientMsgID)
	buf = appendStringField(buf, 4, receiverID)
	buf = appendBytesField(buf, 6, content)
	buf = appendInt64Field(buf, 7, ContentTypeText)
	buf = appendInt64Field(buf, 8, ChatTypeSingle)
	buf = appendInt64Field(buf, 9, sendTimeMs)
	return buf
}

// EncodeGroupChatMessage 编码群聊 ProtoMessage（field 5 = group_id, field 8 = ChatTypeGroup）。
func EncodeGroupChatMessage(clientMsgID, groupID string, content []byte, sendTimeMs int64) []byte {
	buf := make([]byte, 0, len(clientMsgID)+len(groupID)+len(content)+32)
	buf = appendStringField(buf, 1, clientMsgID)
	buf = appendStringField(buf, 5, groupID)
	buf = appendBytesField(buf, 6, content)
	buf = appendInt64Field(buf, 7, ContentTypeText)
	buf = appendInt64Field(buf, 8, ChatTypeGroup)
	buf = appendInt64Field(buf, 9, sendTimeMs)
	return buf
}

// EncodeDeliveryAck 编码 ProtoChatDeliveryAckCommand（1:convId, 2:maxDeliveredSeq, 3:deviceId, 4:opId）。
func EncodeDeliveryAck(conversationID string, maxDeliveredSeq int64, deviceID, opID string) []byte {
	buf := make([]byte, 0, len(conversationID)+len(deviceID)+len(opID)+24)
	buf = appendStringField(buf, 1, conversationID)
	buf = appendInt64Field(buf, 2, maxDeliveredSeq)
	buf = appendStringField(buf, 3, deviceID)
	buf = appendStringField(buf, 4, opID)
	return buf
}

// EncodeReadCommand 编码 ProtoChatReadCommand（1:convId, 2:readSeq, 3:deviceId, 4:opId）。
func EncodeReadCommand(conversationID string, readSeq int64, deviceID, opID string) []byte {
	buf := make([]byte, 0, len(conversationID)+len(deviceID)+len(opID)+24)
	buf = appendStringField(buf, 1, conversationID)
	buf = appendInt64Field(buf, 2, readSeq)
	buf = appendStringField(buf, 3, deviceID)
	buf = appendStringField(buf, 4, opID)
	return buf
}

// ---- Protobuf 轻量 wire 解码 ----

type DecodedChatSendAck struct {
	ServerMsgID   string
	ClientMsgID   string
	SendTime      int64
	AcceptedAt    int64
	AcceptedState int32
}

type DecodedRecvMessage struct {
	ClientMsgID string
	ServerMsgID string
	SenderID    string
	ReceiverID  string
	GroupID     string
	Content     []byte
	ContentType int32
	ChatType    int32
	Seq         int64
	SendTime    int64
}

type DecodedErrorResp struct {
	Code    int32
	Message string
}

type DecodedDeliveryNotify struct {
	ConversationID string
	RecipientID    string
	DeviceID       string
	DeliveredSeq   int64
}

type DecodedReadNotify struct {
	ConversationID string
	ReaderID       string
	ReadSeq        int64
	UpdatedAt      int64
}

// DecodeDeliveryNotify 解析 ProtoChatDeliveryNotify。
func DecodeDeliveryNotify(data []byte) (DecodedDeliveryNotify, error) {
	var out DecodedDeliveryNotify
	for len(data) > 0 {
		tag, n := binary.Uvarint(data)
		if n <= 0 {
			return out, ErrInvalidProtobuf
		}
		data = data[n:]
		field, wire := tag>>3, tag&7
		switch {
		case field >= 1 && field <= 3 && wire == 2:
			value, size, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			switch field {
			case 1:
				out.ConversationID = string(value)
			case 2:
				out.RecipientID = string(value)
			case 3:
				out.DeviceID = string(value)
			}
			data = data[size:]
		case field == 4 && wire == 0:
			value, size, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.DeliveredSeq = int64(value)
			data = data[size:]
		default:
			size, err := skipWireField(data, wire)
			if err != nil {
				return out, err
			}
			data = data[size:]
		}
	}
	return out, nil
}

// DecodeReadNotify 解析 ProtoChatReadNotify。
func DecodeReadNotify(data []byte) (DecodedReadNotify, error) {
	var out DecodedReadNotify
	for len(data) > 0 {
		tag, n := binary.Uvarint(data)
		if n <= 0 {
			return out, ErrInvalidProtobuf
		}
		data = data[n:]
		field, wire := tag>>3, tag&7
		switch {
		case (field == 1 || field == 2) && wire == 2:
			value, size, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			if field == 1 {
				out.ConversationID = string(value)
			} else {
				out.ReaderID = string(value)
			}
			data = data[size:]
		case (field == 3 || field == 4) && wire == 0:
			value, size, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			if field == 3 {
				out.ReadSeq = int64(value)
			} else {
				out.UpdatedAt = int64(value)
			}
			data = data[size:]
		default:
			size, err := skipWireField(data, wire)
			if err != nil {
				return out, err
			}
			data = data[size:]
		}
	}
	return out, nil
}

func skipWireField(data []byte, wireType uint64) (int, error) {
	switch wireType {
	case 0: // varint
		_, n := binary.Uvarint(data)
		if n <= 0 {
			return 0, ErrInvalidProtobuf
		}
		return n, nil
	case 1: // 64-bit
		if len(data) < 8 {
			return 0, ErrInvalidProtobuf
		}
		return 8, nil
	case 2: // length-delimited
		l, n := binary.Uvarint(data)
		if n <= 0 || uint64(len(data)-n) < l {
			return 0, ErrInvalidProtobuf
		}
		return n + int(l), nil
	case 5: // 32-bit
		if len(data) < 4 {
			return 0, ErrInvalidProtobuf
		}
		return 4, nil
	default:
		return 0, fmt.Errorf("%w: unsupported wire type %d", ErrInvalidProtobuf, wireType)
	}
}

func readProtoBytes(data []byte) ([]byte, int, error) {
	l, n := binary.Uvarint(data)
	if n <= 0 || uint64(len(data)-n) < l {
		return nil, 0, ErrInvalidProtobuf
	}
	end := n + int(l)
	return data[n:end], end, nil
}

func readProtoVarint(data []byte) (uint64, int, error) {
	v, n := binary.Uvarint(data)
	if n <= 0 {
		return 0, 0, ErrInvalidProtobuf
	}
	return v, n, nil
}

// DecodeChatSendAck 解析 ProtoChatSendAck。
func DecodeChatSendAck(data []byte) (DecodedChatSendAck, error) {
	var out DecodedChatSendAck
	for len(data) > 0 {
		tag, n := binary.Uvarint(data)
		if n <= 0 {
			return out, ErrInvalidProtobuf
		}
		data = data[n:]
		fieldNum := tag >> 3
		wireType := tag & 0x7

		switch {
		case fieldNum == 1 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.ServerMsgID = string(b)
			data = data[m:]
		case fieldNum == 2 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.ClientMsgID = string(b)
			data = data[m:]
		case fieldNum == 3 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.SendTime = int64(v)
			data = data[m:]
		case fieldNum == 4 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.AcceptedAt = int64(v)
			data = data[m:]
		case fieldNum == 5 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.AcceptedState = int32(v)
			data = data[m:]
		default:
			m, err := skipWireField(data, wireType)
			if err != nil {
				return out, err
			}
			data = data[m:]
		}
	}
	return out, nil
}

// DecodeRecvMessage 解析下行推送的 ProtoMessage 核心字段。
func DecodeRecvMessage(data []byte) (DecodedRecvMessage, error) {
	var out DecodedRecvMessage
	for len(data) > 0 {
		tag, n := binary.Uvarint(data)
		if n <= 0 {
			return out, ErrInvalidProtobuf
		}
		data = data[n:]
		fieldNum := tag >> 3
		wireType := tag & 0x7

		switch {
		case fieldNum == 1 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.ClientMsgID = string(b)
			data = data[m:]
		case fieldNum == 2 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.ServerMsgID = string(b)
			data = data[m:]
		case fieldNum == 3 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.SenderID = string(b)
			data = data[m:]
		case fieldNum == 4 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.ReceiverID = string(b)
			data = data[m:]
		case fieldNum == 5 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.GroupID = string(b)
			data = data[m:]
		case fieldNum == 6 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.Content = append([]byte(nil), b...)
			data = data[m:]
		case fieldNum == 7 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.ContentType = int32(v)
			data = data[m:]
		case fieldNum == 8 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.ChatType = int32(v)
			data = data[m:]
		case fieldNum == 9 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.SendTime = int64(v)
			data = data[m:]
		case fieldNum == 17 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.Seq = int64(v)
			data = data[m:]
		default:
			m, err := skipWireField(data, wireType)
			if err != nil {
				return out, err
			}
			data = data[m:]
		}
	}
	return out, nil
}

// DecodeErrorResp 解析 ProtoErrorResponse。
func DecodeErrorResp(data []byte) (DecodedErrorResp, error) {
	var out DecodedErrorResp
	for len(data) > 0 {
		tag, n := binary.Uvarint(data)
		if n <= 0 {
			return out, ErrInvalidProtobuf
		}
		data = data[n:]
		fieldNum := tag >> 3
		wireType := tag & 0x7

		switch {
		case fieldNum == 1 && wireType == 0:
			v, m, err := readProtoVarint(data)
			if err != nil {
				return out, err
			}
			out.Code = int32(v)
			data = data[m:]
		case fieldNum == 2 && wireType == 2:
			b, m, err := readProtoBytes(data)
			if err != nil {
				return out, err
			}
			out.Message = string(b)
			data = data[m:]
		default:
			m, err := skipWireField(data, wireType)
			if err != nil {
				return out, err
			}
			data = data[m:]
		}
	}
	return out, nil
}
