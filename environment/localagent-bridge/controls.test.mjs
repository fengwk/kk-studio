import assert from 'node:assert/strict';
import { test } from 'node:test';
import { control } from './controls.mjs';
import { Steps } from './steps.mjs';
import { Jobs } from './jobs.mjs';
function setup(session, waiting = true) {
  const frames = [];
  const emit = (type, fields) => frames.push({ type, ...fields });
  const jobs = new Jobs(emit, { stoppable: Boolean(session.stopTask) });
  const steps = new Steps(emit, 'claude');
  const convergence = { running: !waiting, check() {}, touch() {} };
  const ctx = { session, jobs, steps, convergence, finish: outcome => emit('ended', { outcome }), stopJobs: async status => {
    for (const job of jobs.live) { if (session.stopTask) await session.stopTask(job.jobId); jobs.update(job.jobId, { status }, false); }
  } };
  return { ...ctx, frames };
}
test('idle steer uses deliver and input appears before the next step', async () => {
  const calls = [];
  const ctx = setup({ deliver: async (...args) => { calls.push(args); return { landed: 'prompted', result: { kind: 'accepted' } }; } });
  assert.equal((await control({ type: 'steer', requestId: 'r', input: 'hello' }, ctx)).kind, 'accepted');
  ctx.steps.text('text', 'reply'); ctx.steps.close(false);
  assert.equal(calls[0][0], 'hello');
  assert.equal(calls[0][1].when, 'now');
  assert.match(calls[0][1].inputId, /^[0-9a-f-]{36}$/u);
  assert.equal(ctx.frames[0].type, 'input');
  assert.equal(ctx.frames[0].requestId, 'r');
});
test('waiting abort stops native tasks individually before ending and never calls native abort', async () => {
  const calls = [];
  const ctx = setup({ stopTask: async id => { calls.push(id); return { kind: 'accepted' }; }, abort: async () => assert.fail('idle abort') });
  ctx.jobs.update('a', {}); ctx.jobs.update('b', {});
  assert.equal((await control({ type: 'abort' }, ctx)).kind, 'accepted');
  assert.deepEqual(calls, ['a', 'b']);
  assert.equal(ctx.frames.at(-1).outcome.kind, 'aborted');
  assert.equal(ctx.jobs.live.length, 0);
});
test('abort takes effect if the main turn ends while native tasks are being stopped', async () => {
  const ctx = setup({ abort: () => assert.fail('root turn already ended') }, false);
  const stop = Promise.withResolvers();
  ctx.stopJobs = () => stop.promise;
  const aborting = control({ type: 'abort' }, ctx);
  ctx.convergence.running = false;
  stop.resolve();
  assert.equal((await aborting).kind, 'accepted');
  assert.deepEqual(ctx.frames, [{ type: 'ended', outcome: { kind: 'aborted' } }]);
});

test('no_active_turn during an abort is accepted only after observing the root stop', async () => {
  const response = { kind: 'rejected', code: 'no_active_turn' };
  const native = Promise.withResolvers();
  const invoked = Promise.withResolvers();
  const ctx = setup({ abort() { invoked.resolve(); return native.promise; } }, false);
  const aborting = control({ type: 'abort' }, ctx);
  await invoked.promise;
  ctx.convergence.running = false;
  native.resolve(response);
  assert.equal((await aborting).kind, 'accepted');
  assert.equal(ctx.frames.at(-1).outcome.kind, 'aborted');
  const active = setup({ abort: async () => response }, false);
  assert.partialDeepStrictEqual(await control({ type: 'abort' }, active), response);
  assert.deepEqual(active.frames, []);
});

test('stopping an evicted terminal job does not resend a native stop', async () => {
  const calls = [];
  const ctx = setup({ stopTask: async id => { calls.push(id); return { kind: 'accepted' }; } });
  for (let i = 0; i <= 1024; i++) ctx.jobs.update(`j${i}`, { status: 'CANCELLED' });
  assert(!ctx.jobs.terminal.has('j0'));
  assert.equal((await control({ type: 'stop_job', jobId: 'j0' }, ctx)).kind, 'accepted');
  assert.deepEqual(calls, []);
});

test('unsupported single-job stop and unknown control receipts remain explicit', async () => {
  const ctx = setup({ answerQuestion: async () => { throw new Error('lost receipt'); } });
  assert.equal((await control({ type: 'stop_job', jobId: 'a' }, ctx)).code, 'unsupported');
  assert.equal((await control({ type: 'answer', requestId: 'a', answer: {} }, ctx)).kind, 'unknown');
  assert.equal((await control({ type: 'steer', input: 'x' }, ctx)).code, 'unsupported');
});

test('unknown delivery without native consumption evidence cannot label an unrelated step as input', async () => {
  const ctx = setup({ deliver: async () => { throw new Error('delivery unknown'); } });
  assert.equal((await control({ type: 'steer', requestId: 'unknown', input: 'hello' }, ctx)).kind, 'unknown');
  ctx.steps.text('text', 'unrelated receipt'); ctx.steps.close(false);
  assert(!ctx.frames.some(frame => frame.type === 'input'));
});

test('queued delivery waits for matching native activation rather than the next unrelated response', async () => {
  let inputId;
  const ctx = setup({ deliver: async (_, options) => { inputId = options.inputId; return { landed: 'queued', result: { kind: 'accepted' } }; } });
  await control({ type: 'steer', requestId: 'queued', input: 'hello' }, ctx);
  ctx.steps.text('text', 'current response'); ctx.steps.close(false);
  assert(!ctx.frames.some(f => f.type === 'input'));
  assert.equal(ctx.steps.pendingInputs, true);
  ctx.steps.inputEvidence({ kind: 'turn_active', inputId });
  ctx.steps.text('text', 'queued response'); ctx.steps.close(false);
  assert.equal(ctx.frames.find(f => f.type === 'input').requestId, 'queued');
  assert.equal(ctx.steps.pendingInputs, false);
});
