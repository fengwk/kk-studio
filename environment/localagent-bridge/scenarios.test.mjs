import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import fixture from './pi-fixture.mjs';
import { test } from 'node:test';
import { scenario } from './scenario-support.mjs';
import { registerScenarios } from './scenario-cases.mjs';
registerScenarios(test, scenario);

test('pi fixture publishes all and only active jobs with their own kinds', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const snapshots = [], receipts = [];
  let tool;
  fixture({ on() {}, registerProvider() {}, registerTool(value) { tool = value; },
    sendMessage(message) { receipts.push(message.details.jobs[0].id); } });
  const ctx = { ui: { setStatus(key, value) {
    assert.equal(key, 'pi-base:jobs');
    snapshots.push(JSON.parse(value).jobs.map(({ id, kind, status }) => [id, kind, status]));
  } } };
  for (const kind of ['subagent', 'shell']) await tool.execute(kind, { kind, title: kind }, undefined, undefined, ctx);
  t.mock.timers.tick(900);
  const first = ['job-1', 'subagent', 'running'], second = ['job-2', 'shell', 'running'];
  assert.deepEqual(snapshots, [[first], [first, second], [second], []]);
  assert.deepEqual(receipts, ['job-1', 'job-2']);
});

test('pi RPC defaults to the locked CLI despite a conflicting PATH', async () => {
  const bin = await mkdtemp(join(tmpdir(), 'pi-path-'));
  const original = process.env.PATH;
  try {
    const windows = process.platform === 'win32';
    await writeFile(join(bin, windows ? 'pi.cmd' : 'pi'), windows ? '@exit /b 42\r\n' : '#!/bin/sh\nexit 42\n', { mode: 0o700 });
    process.env.PATH = bin;
    const frames = await scenario('pi', 'PING');
    assert(frames.some(frame => frame.type === 'text' && frame.text.includes('PONG')));
  } finally {
    process.env.PATH = original;
    await rm(bin, { recursive: true, force: true });
  }
});

test('a refused native task stop does not fabricate cancellation or end the session', { timeout: 10000 }, async () => {
  const frames = await scenario('claude', 'BEGIN_AGENT', (frame, send) => {
    if (frame.type === 'waiting') send({ type: 'abort' });
    if (frame.type === 'result' && frame.id === 2 && frame.outcome.kind === 'unknown') {
      send({ type: 'steer', requestId: 'ping', input: 'PING' });
    }
  }, { env: { KK_FIXTURE_STOP_REFUSED: '1' } });
  assert.deepEqual(frames.find(f => f.type === 'result' && f.id === 2)?.outcome, { kind: 'unknown', code: 'operation_failed' });
  assert.deepEqual(frames.filter(f => f.type === 'job' && f.job.status !== 'RUNNING').map(f => f.job.status), ['COMPLETED']);
  assert.equal(frames.find(f => f.type === 'ended')?.outcome.kind, 'completed');
});
