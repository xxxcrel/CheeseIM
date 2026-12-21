import ws from 'k6/ws';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const VUS = Number(__ENV.CONNECTIONS || 20);
const RAMP = __ENV.RAMP || '10s';
const HOLD = __ENV.HOLD || '30s';
const RAMP_DOWN = __ENV.RAMP_DOWN || '10s';
const MESSAGE_RATE = Number(__ENV.MESSAGE_RATE || 10);
const HEARTBEAT_MS = Number(__ENV.HEARTBEAT_MS || 15000);
const DRAIN_MS = Number(__ENV.DRAIN_MS || 3000);
const TOKENS_FILE = __ENV.TOKENS_FILE || __ENV.TICKETS_FILE || './tickets.json';
const tokens = JSON.parse(open(TOKENS_FILE));

function parseDurationMs(text) {
  const match = String(text || '').trim().match(/^(\d+)(ms|s|m|h)?$/);
  if (!match) return 0;
  const value = Number(match[1]);
  const unit = match[2] || 's';
  if (unit === 'ms') return value;
  if (unit === 's') return value * 1000;
  if (unit === 'm') return value * 60 * 1000;
  if (unit === 'h') return value * 3600 * 1000;
  return value * 1000;
}

const RAMP_MS = parseDurationMs(RAMP);
const HOLD_MS = parseDurationMs(HOLD);
const RAMP_DOWN_MS = parseDurationMs(RAMP_DOWN);

const authOk = new Counter('im_auth_ok');
const chatSent = new Counter('im_chat_sent');
const brokerAccepted = new Counter('im_broker_accepted');
const receivedUnique = new Counter('im_received_unique');
const receivedDuplicate = new Counter('im_received_duplicate');
const deliveryAckSent = new Counter('im_delivery_ack_sent');
const readAckSent = new Counter('im_read_ack_sent');
const protocolErrors = new Counter('im_protocol_errors');
const connectionFailures = new Rate('im_connection_failures');
const brokerAckLatency = new Trend('im_broker_ack_latency', true);
// 对账明细通过 console output 汇集各 VU，避免将业务 ID 用作指标标签。

function record(kind, identity, fields = {}) {
  if (__ENV.RECONCILE === 'true') {
    console.log(JSON.stringify({ kind, userId: identity.userId, deviceId: identity.deviceId, ...fields }));
  }
}

export const options = {
  scenarios: {
    im_connections: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: RAMP, target: VUS },
        { duration: HOLD, target: VUS },
        { duration: RAMP_DOWN, target: 0 },
      ],
      gracefulRampDown: '5s',
    },
  },
  thresholds: {
    checks: ['rate>0.99'],
    im_connection_failures: ['rate<0.01'],
    im_protocol_errors: ['count==0'],
  },
};

export default function () {
  if (exec.vu.iterationInInstance > 0) {
    sleep(1);
    return;
  }
  const identity = tokens[exec.vu.idInTest - 1];
  if (!identity) {
    connectionFailures.add(true);
    throw new Error(`tokens/tickets 文件缺少 VU ${exec.vu.idInTest} 的身份配置`);
  }
  const authToken = identity.token || identity.ticket;
  const pending = new Map();
  const received = new Set();
  let authenticated = false;
  let sequence = 0;
  const url = identity.wsUrl || __ENV.WS_URL || 'ws://127.0.0.1:5147/ws';
  const scenarioStart = exec.scenario.startTime;
  const sendStartAt = scenarioStart + RAMP_MS + 1000;
  const sendStopAt = scenarioStart + RAMP_MS + HOLD_MS;
  const closeAt = Math.min(sendStopAt + DRAIN_MS, scenarioStart + RAMP_MS + HOLD_MS + Math.max(1000, RAMP_DOWN_MS - 1000));

  const response = ws.connect(url, {}, (socket) => {
    socket.on('open', () => socket.sendBinary(clientEnvelope(10, requestId('auth'), 10,
      stringField(1, authToken))));

    socket.on('message', () => {
      protocolErrors.add(1);
    });

    socket.on('binaryMessage', (data) => {
      const envelope = parseMessage(new Uint8Array(data));
      const command = numberValue(envelope.get(1));
      const request = stringValue(envelope.get(2));
      if (command === 10) {
        const auth = parseMessage(envelope.get(10) || new Uint8Array());
        if (authenticated || stringValue(auth.get(1)) !== identity.userId) {
          protocolErrors.add(1);
          return;
        }
        authenticated = true;
        record('auth', identity);
        authOk.add(1);
        return;
      }
      if (command === 31) {
        const ack = parseMessage(envelope.get(12) || new Uint8Array());
        const serverMsgId = stringValue(ack.get(1));
        const clientMsgId = stringValue(ack.get(2));
        record('accept', identity, { request, serverMsgId, clientMsgId, acceptedAt: Date.now() });
        const startedAt = pending.get(request);
        if (startedAt !== undefined && serverMsgId && clientMsgId === request && numberValue(ack.get(5)) === 1) {
          brokerAccepted.add(1);
          const elapsed = Date.now() - startedAt;
          if (elapsed >= 0) brokerAckLatency.add(elapsed);
          else protocolErrors.add(1);
          pending.delete(request);
        } else {
          protocolErrors.add(1);
        }
        return;
      }
      if (command === 32) {
        onChatMessage(socket, envelope.get(13), identity, received);
        return;
      }
      if (command === 90) {
        protocolErrors.add(1);
      }
    });

    socket.on('error', () => connectionFailures.add(true));
    socket.setInterval(() => {
      if (authenticated) socket.sendBinary(clientEnvelope(20, requestId('hb')));
    }, HEARTBEAT_MS);

    const perVuIntervalMs = MESSAGE_RATE <= 0
      ? 2147483647
      : Math.max(1, Math.round(1000 * VUS / MESSAGE_RATE));
    socket.setInterval(() => {
      const now = Date.now();
      if (!authenticated || now < sendStartAt || now >= sendStopAt) return;
      sequence += 1;
      const req = requestId(`send-${sequence}`);
      pending.set(req, now);
      record('send', identity, { clientMsgId: req, sentAt: now });
      socket.sendBinary(clientEnvelope(30, req, 11, chatMessage(identity, req)));
      chatSent.add(1);
    }, perVuIntervalMs);

    const remainingMs = Math.max(500, closeAt - Date.now());
    socket.setTimeout(() => socket.close(), remainingMs);
  });

  connectionFailures.add(response && response.status === 101 ? false : true);
  check(response, { 'WebSocket upgrade is 101': (r) => r && r.status === 101 });
}

function onChatMessage(socket, payload, identity, received) {
  if (!payload) return;
  const message = parseMessage(payload);
  const serverMsgId = stringValue(message.get(2));
  const senderId = stringValue(message.get(3));
  const receiverId = stringValue(message.get(4));
  const groupId = stringValue(message.get(5));
  const clientMsgId = stringValue(message.get(1));
  const seq = numberValue(message.get(17));
  const fields = { serverMsgId, senderId, receiverId, groupId, clientMsgId, seq: String(seq) };
  record('receive', identity, { ...fields, receivedAt: Date.now() });
  if (!serverMsgId || seq <= 0) {
    protocolErrors.add(1);
    return;
  }
  if (received.has(serverMsgId)) {
    receivedDuplicate.add(1);
    return;
  }
  received.add(serverMsgId);
  receivedUnique.add(1);
  const conversationId = groupId ? `g:${groupId}` : privateConversationId(receiverId, senderId);
  const op = requestId(`delivery-${serverMsgId}`);
  const delivery = concat(
    stringField(1, conversationId), intField(2, seq),
    stringField(3, identity.deviceId), stringField(4, op));
  socket.sendBinary(clientEnvelope(37, op, 15, delivery));
  record('ack', identity, { ...fields, conversationId, op });
  deliveryAckSent.add(1);
  if ((__ENV.SEND_READ_ACK || 'true') === 'true') {
    const readOp = requestId(`read-${seq}`);
    const read = concat(
      stringField(1, conversationId), intField(2, seq),
      stringField(3, identity.deviceId));
    socket.sendBinary(clientEnvelope(33, readOp, 12, read));
    readAckSent.add(1);
  }
}

function chatMessage(identity, clientMsgId) {
  return concat(
    stringField(1, clientMsgId),
    identity.groupId ? stringField(5, identity.groupId) : stringField(4, identity.peerId),
    bytesField(6, utf8Encode(`k6:${clientMsgId}`)),
    intField(7, 101), intField(8, identity.groupId ? 2 : 1), intField(9, Date.now()));
}

function clientEnvelope(command, request, payloadField, payload) {
  const fields = [intField(1, command), stringField(2, request)];
  if (payloadField && payload) fields.push(bytesField(payloadField, payload));
  return concat(...fields).buffer;
}

function requestId(prefix) {
  return `k6-${__ENV.RUN_ID || 'smoke'}-${exec.vu.idInTest}-${prefix}-${Date.now()}`;
}

function privateConversationId(left, right) {
  return left < right ? `s:${left}:${right}` : `s:${right}:${left}`;
}

function intField(field, value) { return concat(varint((field << 3) | 0), varint(value)); }
function stringField(field, value) { return bytesField(field, utf8Encode(String(value))); }
function bytesField(field, value) { return concat(varint((field << 3) | 2), varint(value.length), value); }
function concat(...parts) {
  const length = parts.reduce((sum, part) => sum + part.length, 0);
  const out = new Uint8Array(length);
  let offset = 0;
  for (const part of parts) { out.set(part, offset); offset += part.length; }
  return out;
}
function varint(value) {
  let n = BigInt(value);
  const out = [];
  while (n > 127n) { out.push(Number((n & 127n) | 128n)); n >>= 7n; }
  out.push(Number(n));
  return Uint8Array.from(out);
}
function parseMessage(bytes) {
  const fields = new Map();
  for (let i = 0; i < bytes.length;) {
    const tag = readVarint(bytes, i); i = tag.next;
    const field = Number(tag.value >> 3n);
    const wire = Number(tag.value & 7n);
    if (wire === 0) {
      const value = readVarint(bytes, i); i = value.next; fields.set(field, value.value);
    } else if (wire === 2) {
      const size = readVarint(bytes, i); i = size.next;
      const end = i + Number(size.value); fields.set(field, bytes.slice(i, end)); i = end;
    } else {
      throw new Error(`不支持的 protobuf wire type: ${wire}`);
    }
  }
  return fields;
}
function readVarint(bytes, start) {
  let value = 0n; let shift = 0n; let i = start;
  while (i < bytes.length) {
    const b = BigInt(bytes[i++]); value |= (b & 127n) << shift;
    if ((b & 128n) === 0n) return { value, next: i };
    shift += 7n;
  }
  throw new Error('截断的 protobuf varint');
}
function numberValue(value) { return typeof value === 'bigint' ? Number(value) : 0; }
function stringValue(value) { return value ? utf8Decode(value) : ''; }
function utf8Encode(value) {
  const encoded = unescape(encodeURIComponent(value));
  const out = new Uint8Array(encoded.length);
  for (let i = 0; i < encoded.length; i += 1) {
    out[i] = encoded.charCodeAt(i);
  }
  return out;
}
function utf8Decode(value) {
  let encoded = '';
  for (const byte of value) encoded += String.fromCharCode(byte);
  return decodeURIComponent(escape(encoded));
}
