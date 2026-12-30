import assert from 'node:assert/strict';
import { PassThrough, Writable } from 'node:stream';
import { test } from 'node:test';
import { eventsOf } from '@botiverse/oar/observe';
import { serve } from './protocol.mjs';

// OAR projects a prompt request as turn_started before the admission response.
// Use its actual record projection; refusal has no native turn_ended.
for (const receiptGrace of [false, true]) test(`a refused idle prompt converges during ${receiptGrace ? 'receipt grace' : 'background waiting'}`, { timeout: 3000 }, async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const graceMillis = 50;
  const input = new PassThrough();
  t.after(() => input.destroy());
  const settled = Promise.withResolvers();
  const started = Promise.withResolvers();
  const refused = Promise.withResolvers();
  const frames = [];
  const output = new Writable({ write(chunk, _, done) {
    const frame = JSON.parse(chunk);
    frames.push(frame);
    if (frame.type === 'result' && frame.id === 1) started.resolve();
    if (frame.type === 'result' && frame.id === 2) refused.resolve();
    done();
  } });
  const rawObservers = new Set();
  let observe, seq = 0;
  const actions = new Map();
  const append = record => {
    const full = { sessionId: '00042', agentPath: [], seq: ++seq, receivedAt: 0, ...record };
    if (full.kind === 'request') actions.set(full.id, full.body.kind);
    for (const raw of rawObservers) raw(full);
    for (const event of eventsOf(full, actions)) observe?.(event);
  };
  const frame = (...events) => append({ kind: 'frame', body: { events } });
  const refusal = { kind: 'rejected', code: 'error' };
  serve(async plan => {
    assert.equal(plan.runId, '9007199254740993');
    assert.equal(plan.nativeSessionId, '00042');
    return {
      id: '00042', records: () => [],
      rawEvents(fn) { rawObservers.add(fn); return () => rawObservers.delete(fn); },
      events(fn) { observe = fn; return () => { observe = undefined; }; },
      async prompt() {
        frame({ kind: 'task_started', taskId: 'child', taskType: 'agent', background: true });
        frame({ kind: 'turn_ended', outcome: { kind: 'completed' } });
        if (receiptGrace) frame({ kind: 'task_ended', taskId: 'child', status: 'completed' });
        return { kind: 'accepted' };
      },
      async deliver(text, { inputId }) {
        append({ kind: 'request', id: 'prompt-2', direction: 'toRuntime', body: { kind: 'prompt', input: text, inputId } });
        append({ kind: 'response', requestId: 'prompt-2', body: refusal });
        if (!receiptGrace) frame({ kind: 'task_ended', taskId: 'child', status: 'cancelled' });
        return { landed: 'rejected', result: refusal };
      },
      async dispose() { rawObservers.clear(); },
    };
  }, { input, output, graceMillis, onSettled: settled.resolve });
  const send = command => input.write(`${JSON.stringify(command)}\n`);
  send({ type: 'start', id: 1, streamEpoch: 'epoch', plan: { runId: '9007199254740993', nativeSessionId: '00042', runtime: 'claude', input: 'start' } });
  await started.promise;
  assert(frames.some(frame => frame.type === 'waiting'));
  if (receiptGrace) t.mock.timers.tick(graceMillis - 1);
  send({ type: 'steer', id: 2, requestId: 'steer-2', input: 'offline' });
  await refused.promise;
  if (receiptGrace) {
    assert(!frames.some(frame => frame.type === 'ended'));
    t.mock.timers.tick(graceMillis);
  }
  await settled.promise;
  assert.deepEqual(frames.filter(f => f.type === 'result').map(({ id, outcome }) => [id, outcome]), [
    [1, { kind: 'accepted' }], [2, refusal],
  ]);
  assert(!frames.some(f => ['resumed', 'input'].includes(f.type)));
  assert.deepEqual(frames.filter(f => f.type === 'ended').map(f => f.outcome), [{ kind: 'completed' }]);
});

test('bridge rejects noncanonical or out-of-range runId before opening the native session', async () => {
  for (const runId of [undefined, 1, '0', '01', '1\n', '+1', '9223372036854775808']) {
    const input = new PassThrough();
    const settled = Promise.withResolvers();
    const frames = [];
    const output = new Writable({ write(chunk, _, done) { frames.push(JSON.parse(chunk)); done(); } });
    let opened = false;
    serve(async () => { opened = true; throw new Error('unexpected open'); }, { input, output, onSettled: settled.resolve });
    input.end(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'epoch', plan: { runId } })}\n`);
    await settled.promise;
    assert.equal(opened, false);
    assert.equal(frames.at(-1).outcome.code, 'invalid_command');
  }
});
