import assert from 'node:assert/strict';
import { test } from 'node:test';
import { control } from './controls.mjs';
import { Convergence } from './convergence.mjs';
import { Jobs } from './jobs.mjs';
import { Steps } from './steps.mjs';
import { assertOrder } from './test-order.mjs';
function setup() {
  const frames = [], timers = new Map(); let id = 0, now = 0;
  const emit = (type, fields) => frames.push({ type, ...fields });
  const clock = { setTimer: (fn, delay) => { timers.set(++id, { fn, delay, due: now + delay }); return id; }, clearTimer: id => timers.delete(id) };
  const steps = new Steps(emit, 'pi', clock);
  let state;
  const jobs = new Jobs(emit, { onReceipt: () => { state.receiptPending = true; }, onChange: () => state.check() });
  state = new Convergence({ emit, steps, jobs, ...clock, graceMillis: 50, idleMillis: 100,
    finish: outcome => { state.dispose(); steps.close(false); emit('ended', { outcome }); },
    stopJobs: async status => { for (const j of jobs.live) jobs.update(j.jobId, { status }, false); },
  });
  async function advance(millis) {
    const until = now + millis;
    while (true) {
      const next = [...timers].filter(([, timer]) => timer.due <= until).sort((a, b) => a[1].due - b[1].due)[0];
      if (!next) break;
      now = next[1].due; timers.delete(next[0]); await next[1].fn();
    }
    now = until;
  }
  return { frames, state, jobs, steps, timers, advance };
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

for (const kind of ['silent tool', 'unanswered question']) {
  test(`running ${kind} has no idle deadline`, async () => {
    const { state, steps, frames, advance } = setup();
    if (kind === 'silent tool') steps.tool({ kind: 'tool_call_started', callId: 'tool', tool: 'bash', input: '{}' });
    else { steps.text('text', 'Question'); steps.flush(); frames.push({ type: 'question', requestId: 'q' }); }
    state.touch(); await advance(250);
    assert(!frames.some(f => f.type === 'ended'));
    assert.equal(state.running, true);
  });
}
test('a pending approval clears elapsed background idle time and withdrawal starts a full interval', async () => {
  const { state, jobs, frames, advance } = setup();
  state.approvals = new Set();
  jobs.update('a', {}); state.end({ kind: 'completed' });
  await advance(99);
  state.approvals.add('approval-1'); state.touch();
  await advance(250);
  assert.equal(jobs.active.size, 1);
  state.approvals.clear(); state.touch();
  await advance(99);
  assert(!frames.some(f => f.type === 'ended'));
  await advance(1);
  assert.equal(frames.at(-1).outcome.code, 'idle_timeout');
});

test('waiting deadline starts on entry, resets on activity, and restarts after resume', async () => {
  const { state, jobs, frames, advance } = setup();
  jobs.update('a', {}); state.end({ kind: 'completed' });
  await advance(80); state.touch(); await advance(80);
  assert(!frames.some(f => f.type === 'ended'));
  state.start(); await advance(200);
  assert(!frames.some(f => f.type === 'ended'));
  state.end({ kind: 'completed' }); await advance(99);
  assert(!frames.some(f => f.type === 'ended'));
  await advance(1);
  assert.equal(frames.at(-1).type, 'ended');
  assert.equal(jobs.terminal.get('a').status, 'TIMED_OUT');
});

for (const receipts of [false, true]) for (const landed of ['steered', 'queued', 'throws']) {
  test(`unapplied ${landed} delivery (receipts=${receipts}) shares grace only after deliver settles`, async () => {
    const { state, steps, jobs, frames, timers, advance } = setup();
    let resolve, reject;
    const delivery = new Promise((yes, no) => { resolve = yes; reject = no; });
    const operation = control({ type: 'steer', requestId: 'r', input: 'hello' }, {
      session: { deliver: () => delivery }, convergence: state, steps, jobs,
    });
    if (receipts) state.receiptPending = true; state.end({ kind: 'completed' });
    await advance(1000);
    assert(!frames.some(f => f.type === 'ended'));
    assert.equal(timers.size, 0);
    if (landed === 'throws') reject(new Error('unknown')); else resolve({ landed, result: { kind: 'accepted' } });
    assert.equal((await operation).kind, landed === 'throws' ? 'unknown' : 'accepted');
    assert(!frames.some(f => f.type === 'ended'));
    await advance(49); assert(!frames.some(f => f.type === 'ended'));
    await advance(1);
    assert.equal(frames.at(-1).type, 'ended');
    assert.equal(frames.filter(f => f.type === 'input').length, landed === 'throws' ? 0 : 1);
    assertOrder(frames);
  });
}
for (const event of ['turn_active', 'turn_started', 'step']) {
  test(`${event} within input grace continues normally`, async () => {
    const { state, steps, frames, advance } = setup();
    steps.inputs.set('id', { requestId: 'r', received: true, accepted: true });
    state.end({ kind: 'completed' }); await advance(49);
    steps.onStart = () => state.start();
    if (event !== 'step') state.start();
    steps.text('text', 'reply'); state.end({ kind: 'completed' });
    await advance(100);
    assert.equal(frames.filter(f => f.type === 'ended').length, 1);
    assert.equal(frames.filter(f => f.type === 'input').length, 1);
    assertOrder(frames);
  });
}

test('abort just before receipt grace expires ends the bridge without aborting the idle native turn', async () => {
  const { state, steps, jobs, frames, advance } = setup();
  jobs.update('a', {});
  state.end({ kind: 'completed' });
  jobs.update('a', { status: 'COMPLETED' });
  await advance(49);
  assert(!frames.some(f => f.type === 'ended'));

  const result = await control({ type: 'abort' }, {
    session: { abort: () => assert.fail('the native turn already ended') },
    convergence: state, steps, jobs, finish: state.finish, stopJobs: state.stopJobs,
  });
  assert.equal(result.kind, 'accepted');
  await advance(100);
  assert.deepEqual(frames.filter(f => f.type === 'ended').map(f => f.outcome), [{ kind: 'aborted' }]);
});

test('delivery arriving during receipt grace suspends the existing deadline', async () => {
  const { state, steps, jobs, frames, advance } = setup();
  state.receiptPending = true; state.end({ kind: 'completed' }); await advance(49);
  let resolve;
  const operation = control({ type: 'steer', requestId: 'r', input: 'hello' }, {
    session: { deliver: () => new Promise(yes => { resolve = yes; }) }, convergence: state, steps, jobs,
  });
  await advance(200); assert(!frames.some(f => f.type === 'ended'));
  resolve({ landed: 'queued', result: { kind: 'accepted' } }); await operation;
  await advance(49); assert(!frames.some(f => f.type === 'ended'));
  await advance(1); assert.equal(frames.at(-1).type, 'ended');
  assert.equal(frames.filter(f => f.type === 'input').length, 1);
});
