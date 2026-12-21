import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const script = fileURLToPath(new URL('./verify-summary.mjs', import.meta.url));
const a = { userId: 'a', deviceId: 'a1', peerId: 'b' };
const b = { userId: 'b', deviceId: 'b1', peerId: 'a' };

function fixture(devices = [a, b], groupId = '') {
  const rows = devices.map((device) => ({ ...device, kind: 'auth' }));
  const clientMsgId = 'client-1';
  const serverMsgId = 'server-1';
  rows.push({ ...devices[0], kind: 'send', clientMsgId, sentAt: 1 }, { ...devices[0], kind: 'accept', clientMsgId, serverMsgId, request: clientMsgId, acceptedAt: 2 });
  for (const device of devices) {
    const delivery = { ...device, clientMsgId, serverMsgId, senderId: 'a', receiverId: groupId ? device.userId : 'b', groupId, seq: '1' };
    rows.push({ ...delivery, kind: 'receive', receivedAt: 2 }, { ...delivery, kind: 'ack', conversationId: groupId ? `g:${groupId}` : 's:a:b', op: device.deviceId });
  }
  return rows;
}

function verify(rows, devices = [a, b], override = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'ws-reconcile-'));
  try {
    const metrics = {};
    for (const [kind, name] of Object.entries({ send: 'im_chat_sent', accept: 'im_broker_accepted', receive: 'im_received_unique', ack: 'im_delivery_ack_sent' })) {
      metrics[name] = { count: rows.filter((event) => event.kind === kind).length };
    }
    writeFileSync(join(dir, 'summary.json'), JSON.stringify({ metrics: { ...metrics, ...override } }));
    writeFileSync(join(dir, 'tickets.json'), JSON.stringify(devices));
    writeFileSync(join(dir, 'events.jsonl'), rows.map((event) => JSON.stringify(event)).join('\n'));
    return spawnSync(process.execPath, [script, join(dir, 'summary.json'), join(dir, 'events.jsonl'), join(dir, 'tickets.json')], {
      env: { ...process.env, CONNECTIONS: String(devices.length) }, encoding: 'utf8',
    });
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('单聊回显与对端分别核对', () => {
  const result = verify(fixture());
  assert.equal(result.status, 0, result.stdout + result.stderr);
});
test('多端及群聊', () => {
  const devices = [a, b, { ...a, deviceId: 'a2' }];
  assert.equal(verify(fixture(devices), devices).status, 0);
  const group = [...devices, { userId: 'c', deviceId: 'c1' }].map((device) => ({ ...device, groupId: 'g1' }));
  assert.equal(verify(fixture(group, 'g1'), group).status, 0);
});
test('空样本、150%、漏收、错收、重复 ACK 与错误用户失败', () => {
  const rows = fixture();
  assert.equal(verify([]).status, 1);
  const extra = rows.filter((event) => event.kind === 'receive' || event.kind === 'ack').slice(0, 2)
    .map((event) => ({ ...event, serverMsgId: 'unexpected', op: 'extra-ack' }));
  assert.equal(verify([...rows, ...extra]).status, 1);
  assert.equal(verify(rows, [a, b], { im_received_unique: { count: 3 } }).status, 1);
  assert.equal(verify(rows.filter((event) => event.kind !== 'receive' || event.userId !== 'b')).status, 1);
  assert.equal(verify(rows.map((event) => event.kind === 'receive' && event.userId === 'b' ? { ...event, serverMsgId: 'wrong' } : event)).status, 1);
  assert.equal(verify([...rows, rows.find((event) => event.kind === 'ack')]).status, 1);
  assert.equal(verify([...rows, rows.find((event) => event.kind === 'accept')]).status, 1);
  assert.equal(verify(rows.map((event) => event.kind === 'receive' && event.userId === 'b' ? { ...event, userId: 'a' } : event)).status, 1);
  assert.equal(verify(rows.map((event) => event.kind === 'receive' ? { ...event, receivedAt: 0 } : event)).status, 1);
  assert.equal(verify(rows.map((event) => event.kind === 'accept' ? { ...event, acceptedAt: undefined } : event)).status, 1);
});
