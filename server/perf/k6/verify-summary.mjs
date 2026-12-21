#!/usr/bin/env node
import { readFileSync } from 'node:fs';

const summary = JSON.parse(readFileSync(process.argv[2] || 'summary.json', 'utf8'));
const count = (name) => summary.metrics?.[name]?.values?.count ?? summary.metrics?.[name]?.count ?? 0;
const sent = count('im_chat_sent');
const accepted = count('im_broker_accepted');
const received = count('im_received_unique');
const duplicates = count('im_received_duplicate');
const deliveryAcks = count('im_delivery_ack_sent');
const minRatio = Number(process.env.MIN_DELIVERY_RATIO || '0.999');
const acceptedRatio = sent === 0 ? 0 : accepted / sent;
const ackRatio = received === 0 ? 0 : deliveryAcks / received;

const [, , , eventsFile, ticketsFile] = process.argv;
if (!eventsFile || !ticketsFile) {
  console.error('必须提供 k6 console output 文件和 ticket 配置');
  process.exit(1);
}
const connections = Number(process.env.CONNECTIONS || 20);
const devices = JSON.parse(readFileSync(ticketsFile, 'utf8')).slice(0, connections);
const deviceKey = (event) => JSON.stringify([event.userId, event.deviceId]);
const deliveryKey = (event) => JSON.stringify([event.serverMsgId, event.userId, event.deviceId]);
const roster = new Map(devices.map((device) => [deviceKey(device), device]));
let failureCount = 0;
const errors = [];
function fail(message) {
  failureCount++;
  if (errors.length < 20) errors.push(message);
}
if (!Number.isInteger(connections) || connections <= 0 || devices.length !== connections || roster.size !== connections) {
  fail('设备配置不足或重复');
}
for (const device of devices) {
  if (!device.userId || !device.deviceId || (!device.groupId && (!device.peerId || device.peerId === device.userId))) {
    fail(`无效设备配置: ${deviceKey(device)}`);
  }
}
const events = { auth: new Map(), send: new Map(), accept: new Map(), receive: new Map(), ack: new Map() };
const ackOps = new Set();
for (const line of readFileSync(eventsFile, 'utf8').split(/\r?\n/)) {
  if (!line.trim()) continue;
  const event = JSON.parse(line);
  const collection = events[event.kind];
  if (!collection || !roster.has(deviceKey(event))) {
    fail('无效设备对账事件');
    continue;
  }
  const key = event.kind === 'auth' ? deviceKey(event)
    : event.kind === 'send' || event.kind === 'accept' ? event.clientMsgId : deliveryKey(event);
  if (collection.has(key)) fail(`重复 ${event.kind}: ${key}`);
  collection.set(key, event);
  if (event.kind === 'ack') {
    if (!event.op || ackOps.has(event.op)) fail(`重复或缺失 delivery ACK op: ${key}`);
    ackOps.add(event.op);
  }
}
if (events.auth.size !== devices.length || events.send.size !== sent || events.accept.size !== accepted ||
    events.receive.size !== received || events.ack.size !== deliveryAcks || count('im_protocol_errors') !== 0 || duplicates !== 0) {
  fail('明细与 summary 计数不一致或存在协议错误、重复事件');
}
const expected = new Map();
const serverIds = new Set();
for (const [clientMsgId, ack] of events.accept) {
  const send = events.send.get(clientMsgId);
  if (!send || ack.request !== clientMsgId || deviceKey(send) !== deviceKey(ack) || !ack.serverMsgId || serverIds.has(ack.serverMsgId)) {
    fail(`无效 broker ACK: ${clientMsgId}`);
    continue;
  }
  serverIds.add(ack.serverMsgId);
  if (!Number.isFinite(ack.acceptedAt - send.sentAt) || ack.acceptedAt < send.sentAt) fail(`broker ACK 延迟样本无效: ${clientMsgId}`);
  const origin = roster.get(deviceKey(send));
  const targets = devices.filter((device) => origin.groupId ? device.groupId === origin.groupId
    : device.userId === origin.peerId || device.userId === origin.userId);
  if (!targets.some((device) => device.userId !== origin.userId)) fail(`缺少对端设备: ${clientMsgId}`);
  for (const target of targets) {
    const kind = target.userId !== origin.userId ? 'peer' : deviceKey(target) === deviceKey(origin) ? 'echo' : 'selfSync';
    const key = deliveryKey({ ...target, serverMsgId: ack.serverMsgId });
    expected.set(key, { kind, clientMsgId, senderId: origin.userId, groupId: origin.groupId || '',
      receiverId: origin.groupId ? target.userId : origin.peerId, sentAt: send.sentAt });
  }
}
const delivery = Object.fromEntries(['peer', 'selfSync', 'echo'].map((kind) => [kind, { expected: 0, matched: 0, missing: 0 }]));
const latencies = { peer: [], selfSync: [], echo: [] };
for (const [key, target] of expected) {
  const stats = delivery[target.kind];
  stats.expected++;
  const receipt = events.receive.get(key);
  if (!receipt) {
    stats.missing++;
    fail(`缺失接收: ${key}`);
  } else if (receipt.clientMsgId !== target.clientMsgId || receipt.senderId !== target.senderId ||
      receipt.receiverId !== target.receiverId || (receipt.groupId || '') !== target.groupId || !(Number(receipt.seq) > 0)) {
    fail(`消息归属错误: ${key}`);
  } else {
    stats.matched++;
    const elapsed = receipt.receivedAt - target.sentAt;
    if (!Number.isFinite(elapsed) || elapsed < 0) fail(`设备解码延迟样本无效: ${key}`);
    else latencies[target.kind].push(elapsed);
  }
}
for (const [key, receipt] of events.receive) {
  if (!expected.has(key)) fail(`非预期接收: ${key}`);
  const ack = events.ack.get(key);
  const conversationId = receipt.groupId ? `g:${receipt.groupId}` : `s:${[receipt.senderId, receipt.receiverId].sort().join(':')}`;
  if (!ack || ack.seq !== receipt.seq || ack.conversationId !== conversationId) fail(`缺失或错误 delivery ACK: ${key}`);
}
for (const key of events.ack.keys()) if (!events.receive.has(key)) fail(`非预期 delivery ACK: ${key}`);
const deliveryRatio = expected.size ? received / expected.size : 0;
if (!sent || !accepted || !delivery.peer.expected || !Number.isFinite(minRatio) || minRatio <= 0 || minRatio > 1 ||
    acceptedRatio < minRatio || acceptedRatio > 1 || deliveryRatio !== 1 || ackRatio !== 1) {
  fail('受理或设备送达阈值未通过');
}
const decodeLatencyMs = Object.fromEntries(Object.entries(latencies).map(([kind, samples]) => {
  samples.sort((left, right) => left - right);
  const percentile = (p) => samples.length ? samples[Math.ceil(samples.length * p) - 1] : null;
  return [kind, { count: samples.length, p50: percentile(0.5), p95: percentile(0.95), p99: percentile(0.99) }];
}));
console.log(JSON.stringify({ sent, accepted, received, duplicates, deliveryAcks, acceptedRatio, deliveryRatio,
  ackRatio, delivery, decodeLatencyMs, failureCount, errors }, null, 2));

if (failureCount) process.exitCode = 1;
