import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Convergence } from './convergence.mjs';
import { Jobs } from './jobs.mjs';
import { Steps } from './steps.mjs';
import { assertOrder } from './test-order.mjs';
function setup() {
  const frames = [], timers = new Map(); let id = 0;
  const emit = (type, fields) => frames.push({ type, ...fields });
  const clock = { setTimer: (fn, delay) => { timers.set(++id, { fn, delay }); return id; }, clearTimer: id => timers.delete(id) };
  const steps = new Steps(emit, 'pi', clock);
  let state;
  const jobs = new Jobs(emit, { onReceipt: id => state.receipts.add(id), onChange: () => state.check() });
  state = new Convergence({ emit, steps, jobs, ...clock, graceMillis: 50, idleMillis: 100,
    finish: outcome => { state.dispose(); steps.close(false); emit('ended', { outcome }); },
    stopJobs: async status => { for (const j of jobs.live) jobs.update(j.jobId, { status }, false); },
  });
  return { frames, state, jobs, steps, timers };
}
test('waiting retains session until receipts are consumed and native execution resumes', () => {
  const { state, jobs, steps, frames, timers } = setup();
  jobs.update('a', {});
  steps.text('text', 'dispatched');
  state.end({ kind: 'completed' });
  assert.equal(frames.at(-1).type, 'waiting');
  jobs.update('a', { status: 'COMPLETED' });
  assert.equal([...timers.values()][0].delay, 50);
  state.start();
  assert.equal(timers.size, 0);
  steps.text('text', 'report');
  state.end({ kind: 'completed' });
  assert.equal(frames.at(-1).type, 'ended');
  assertOrder(frames);
});
test('receipt grace is bounded and stopping jobs creates no pending receipt', () => {
  const { state, jobs, frames, timers } = setup();
  jobs.update('a', {}); jobs.update('a', { status: 'COMPLETED' });
  state.end({ kind: 'completed' });
  assert.notEqual(frames.at(-1).type, 'ended');
  [...timers.values()][0].fn();
  assert.equal(frames.at(-1).type, 'ended');
  const second = setup();
  second.jobs.update('b', {}); second.jobs.update('b', { status: 'CANCELLED' });
  second.state.end({ kind: 'completed' });
  assert.equal(second.frames.at(-1).type, 'ended');
  assert.equal(second.timers.size, 0);
});
test('native activity resets idle deadline and expiry emits terminal jobs before ended', async () => {
  const { state, jobs, steps, frames, timers } = setup();
  jobs.update('a', {}); jobs.update('b', {});
  steps.text('text', 'waiting'); state.end({ kind: 'completed' });
  state.touch(); const old = [...timers.keys()][0]; state.touch();
  assert.equal(timers.has(old), false);
  const idle = [...timers.values()].find(t => t.delay === 100);
  await idle.fn();
  assert.deepEqual(frames.slice(-3).map(f => f.type), ['job', 'job', 'ended']);
  assert.equal(jobs.live.length, 0);
  assert(frames.slice(-3, -1).every(f => f.job.status === 'TIMED_OUT'));
  assertOrder(frames);
});

test('receipt grace defers continues until the next native step actually starts', () => {
  const { state, jobs, steps, frames } = setup();
  jobs.update('a', {});
  steps.text('text', 'main');
  jobs.update('a', { status: 'COMPLETED' });
  state.end({ kind: 'completed' });
  assert.equal(frames.filter(f => f.type === 'step').length, 0);
  state.start(); steps.text('text', 'receipt answer'); state.end({ kind: 'completed' });
  assert.deepEqual(frames.filter(f => f.type === 'step').map(f => f.continues), [true, false]);
  assertOrder(frames);
});
