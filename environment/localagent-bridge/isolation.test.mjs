import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { PassThrough } from 'node:stream';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { serve } from './protocol.mjs';

const fixture = fileURLToPath(new URL('./dist/fixture.mjs', import.meta.url));

function makeStubSession(overrides = {}) {
  const rawObservers = new Set();
  const eventObservers = new Set();
  const ready = Promise.withResolvers();
  let disposed = 0;
  const session = {
    id: 'stub-session',
    records: () => [],
    rawEvents(observer) {
      rawObservers.add(observer);
      return () => rawObservers.delete(observer);
    },
    events(observer) {
      eventObservers.add(observer);
      return () => eventObservers.delete(observer);
    },
    ready: ready.promise,
    async prompt() {
      ready.resolve();
      return { kind: 'accepted' };
    },
    async abort() {
      return { kind: 'accepted' };
    },
    async dispose() {
      disposed++;
    },
    emitRaw(record) {
      for (const observer of [...rawObservers]) observer(record);
    },
    emitEvent(event) {
      for (const observer of [...eventObservers]) observer(event);
    },
    get disposed() {
      return disposed;
    },
    ...overrides,
  };
  return session;
}

async function runServeInProcess(open, options = {}) {
  const input = new PassThrough();
  const output = new PassThrough();
  const chunks = [];
  output.setEncoding('utf8').on('data', chunk => chunks.push(chunk));
  let exitCode = 0;
  let forceExitCode;
  const done = Promise.withResolvers();
  const errors = [];
  serve(open, {
    input,
    output,
    exit(code) { exitCode = code; },
    forceExit(code) { forceExitCode = code; done.resolve(); },
    onError(message) { errors.push(message); },
    onSettled() { done.resolve(); },
    ...options,
  });
  return {
    input,
    output,
    errors,
    get exitCode() { return forceExitCode ?? exitCode; },
    frames() {
      return chunks.join('').split('\n').filter(Boolean).map(line => JSON.parse(line));
    },
    waitDone: done.promise,
  };
}

test('resume and fresh retry share transient variables without logging failed opens', { timeout: 3000 }, async () => {
  const attempts = [];
  const bridge = await runServeInProcess(async (plan, _, env) => {
    attempts.push([plan.nativeSessionId, env?.SESSION_ONLY]);
    throw new Error(`failed with ${env?.SESSION_ONLY}`);
  });
  bridge.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'epoch',
    plan: { runId: '42', nativeSessionId: 'saved', freshSessionPrefix: 'prefix' },
    sessionEnv: { SESSION_ONLY: 'synthetic' } })}\n`);
  await bridge.waitDone;
  assert.deepEqual(attempts, [['saved', 'synthetic'], [undefined, 'synthetic']]);
  assert.equal(bridge.frames()[0].outcome.code, 'session_open_failed');
  assert.ok(!JSON.stringify([bridge.errors, bridge.frames()]).includes('synthetic'));
});

async function awaitWithTimeout(promise, label, ms = 2000) {
  await Promise.race([
    promise,
    new Promise((_, reject) => setTimeout(() => reject(new Error(`timed out waiting for ${label}`)), ms)),
  ]);
}

test('newline-less oversized stdin line fails immediately, disposes session, and exits non-zero', { timeout: 5000 }, async t => {
  const child = spawn(process.execPath, [fixture], { stdio: ['pipe', 'pipe', 'pipe'] });
  t.after(() => child.kill());
  let stdout = '';
  let stderr = '';
  child.stdout.setEncoding('utf8').on('data', chunk => { stdout += chunk; });
  child.stderr.setEncoding('utf8').on('data', chunk => { stderr += chunk; });
  const exited = once(child, 'exit');
  child.stdin.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'stdin-limit', plan: { runId: '9007199254740993', cwd: process.cwd(), input: 'wait-for-abort' } })}\n`);
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('session did not start')), 3000);
    child.stdout.on('data', () => {
      if (stdout.includes('"type":"session"')) { clearTimeout(timer); resolve(); }
    });
  });
  // Write 9 MiB with NO newline and keep stdin open; bridge must fail immediately without waiting for \n.
  child.stdin.on('error', () => {});
  child.stdin.write(Buffer.alloc(9 << 20, 0x61));
  const [code, signal] = await exited;
  assert.equal(signal, null);
  assert.notEqual(code, 0, `expected non-zero exit for oversized stdin without newline, stderr=${stderr}`);
  const frames = stdout.split('\n').filter(Boolean).map(line => JSON.parse(line));
  const ended = frames.find(f => f.type === 'ended');
  assert(ended, `expected structured ended frame, got frames=${JSON.stringify(frames)}`);
  assert.equal(ended.outcome.kind, 'failed');
  assert.equal(ended.outcome.code, 'input_too_large');
});

test('oversized newline-terminated stdin line before start fails immediately and exits non-zero', { timeout: 5000 }, async () => {
  const harness = await runServeInProcess(async () => makeStubSession(), { maxInputBytes: 256 });
  harness.input.write(`${'a'.repeat(300)}\n`);
  await awaitWithTimeout(harness.waitDone, 'oversized start stdin');
  assert.notEqual(harness.exitCode, 0);
  const ended = harness.frames().find(f => f.type === 'ended');
  assert(ended && ended.outcome.kind === 'failed' && ended.outcome.code === 'input_too_large');
});

test('expired and over-budget identities never abort a long session, and end settles jobs in order', { timeout: 15000 }, async () => {
  const session = makeStubSession();
  const harness = await runServeInProcess(async () => session);
  harness.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'jobs', plan: { runId: '9007199254740993', runtime: 'claude', input: 'hi' } })}\n`);
  await session.ready;
  const emit = fields => session.emitEvent({ sessionId: session.id, ...fields });
  emit({ kind: 'task_started', taskId: 'live', background: true });
  emit({ kind: 'task_started', taskId: 'pending', background: true });
  emit({ kind: 'task_updated', taskId: 'pending', status: 'completed' });
  for (let i = 0; i <= 1024; i++) emit({ kind: 'task_started', taskId: `f${i}`, background: false });
  // Background-only patch for an evicted foreground task re-admits it without aborting.
  emit({ kind: 'task_updated', taskId: 'f0', background: true });
  // Cross the 65536 total identity budget with fresh foreground task IDs.
  for (let i = 0; i < 66000; i++) emit({ kind: 'task_started', taskId: `churn-${i}`, background: false });
  emit({ kind: 'task_started', taskId: 'after-budget', background: true });
  emit({ kind: 'turn_ended', outcome: { kind: 'completed' } });
  // Turn end with live background jobs enters waiting; an explicit abort then finalizes them.
  harness.input.write(`${JSON.stringify({ type: 'abort', id: 2 })}\n`);
  await harness.waitDone;
  const frames = harness.frames();
  assert(!frames.some(f => f.type === 'ended' && f.outcome.code === 'observer_failed'));
  const jobs = frames.filter(f => f.type === 'job').map(f => [f.job.jobId, f.job.status]);
  // Expired foreground f0 was promoted and finalized with the remaining live jobs in first-seen order.
  assert.deepEqual(jobs.filter(([id]) => id === 'live' || id === 'pending' || id === 'f0' || id === 'after-budget'), [
    ['live', 'RUNNING'], ['pending', 'RUNNING'], ['f0', 'RUNNING'], ['after-budget', 'RUNNING'],
    ['pending', 'COMPLETED'], ['live', 'CANCELLED'], ['f0', 'CANCELLED'], ['after-budget', 'CANCELLED'],
  ]);
  const sequenced = frames.filter(f => f.type !== 'result');
  assert.equal(sequenced.at(-1).type, 'ended');
  assert.equal(sequenced.at(-1).outcome.kind, 'aborted');
  assert.equal(session.disposed, 1);
  assert.equal(harness.exitCode, 0);
});

test('background-only promotion of evicted foreground task enters waiting and finalizes on task_ended', { timeout: 5000 }, async () => {
  const timers = new Set();
  const session = makeStubSession();
  const harness = await runServeInProcess(async () => session, {
    setTimer(fn) { const entry = { fn }; timers.add(entry); return entry; },
    clearTimer(entry) { timers.delete(entry); },
  });
  harness.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'promote-expired', plan: { runId: '9007199254740993', runtime: 'claude', input: 'hi' } })}\n`);
  await session.ready;
  const emit = fields => session.emitEvent({ sessionId: session.id, ...fields });
  for (let i = 0; i <= 1024; i++) emit({ kind: 'task_started', taskId: `f${i}`, background: false });
  emit({ kind: 'task_updated', taskId: 'f0', background: true });
  emit({ kind: 'turn_ended', outcome: { kind: 'completed' } });
  assert(harness.frames().some(f => f.type === 'waiting' && f.jobs === 1));
  assert(!harness.frames().some(f => f.type === 'ended'));
  assert.equal(session.disposed, 0);

  emit({ kind: 'task_ended', taskId: 'f0', status: 'completed', summary: 'done' });
  assert.equal(harness.frames().filter(f => f.type === 'job' && f.job.jobId === 'f0' && f.job.status === 'COMPLETED').length, 1);
  for (const entry of [...timers]) entry.fn();
  await harness.waitDone;
  const ended = harness.frames().filter(f => f.type === 'ended');
  assert.equal(ended.length, 1);
  assert.equal(ended[0].outcome.kind, 'completed');
  assert.equal(session.disposed, 1);
  assert.equal(harness.exitCode, 0);
});

test('synchronous throw in events and rawEvents observers fails execution, disposes session, and exits non-zero', { timeout: 5000 }, async () => {
  for (const mode of ['events', 'rawEvents']) {
    const session = makeStubSession({
      contextUsage() {
        throw new Error('boom inside events observer');
      },
    });
    // Mirror @botiverse/oar/dist/shared/session-kernel.js deliver(), which catches observer throws.
    const oarDeliveringSession = {
      ...session,
      rawEvents(observer) {
        return session.rawEvents(record => {
          try { observer(record); } catch {}
        });
      },
      events(observer) {
        return session.events(event => {
          try { observer(event); } catch {}
        });
      },
    };
    const harness = await runServeInProcess(async () => oarDeliveringSession);
    harness.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: `obs-${mode}`, plan: { runId: '9007199254740993', cwd: process.cwd(), runtime: 'pi', input: 'hi' } })}\n`);
    await awaitWithTimeout(session.ready, 'session prompt');
    if (mode === 'events') {
      session.emitEvent({ kind: 'usage', sessionId: session.id, usage: { tokens: { input: 10, output: 5, cacheRead: 0, cacheWrite: 0 } } });
    } else {
      // Null record.body triggers a synchronous TypeError inside rawEvents observer.
      session.emitRaw({ kind: 'frame', sessionId: session.id, agentPath: [], body: null });
    }
    await awaitWithTimeout(harness.waitDone, `${mode} observer exception`);
    assert.equal(session.disposed, 1, `${mode}: session.dispose() must be called`);
    assert.notEqual(harness.exitCode, 0, `${mode}: observer failure must exit non-zero`);
    const ended = harness.frames().find(f => f.type === 'ended');
    assert(ended && ended.outcome.kind === 'failed' && ended.outcome.code === 'observer_failed',
      `${mode}: expected observer_failed ended frame, got ${JSON.stringify(harness.frames())}`);
  }
});

test('single oversized stdout frame fails cleanly with structured ended frame, disposes session, and exits non-zero', { timeout: 5000 }, async () => {
  const session = makeStubSession();
  const harness = await runServeInProcess(async () => session, { maxOutputBytes: 256 });
  harness.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'frame-limit', plan: { runId: '9007199254740993', cwd: process.cwd(), runtime: 'claude', input: 'hi' } })}\n`);
  await awaitWithTimeout(session.ready, 'session prompt');
  // Emit text that exceeds maxOutputBytes (256) and flush it by ending the turn.
  session.emitEvent({ kind: 'text_delta', sessionId: session.id, text: 'Q'.repeat(400) });
  session.emitEvent({ kind: 'turn_ended', sessionId: session.id, outcome: { kind: 'completed' } });
  await awaitWithTimeout(harness.waitDone, 'oversized output frame');
  assert.equal(session.disposed, 1, 'session.dispose() must be called on oversized output frame');
  assert.notEqual(harness.exitCode, 0, 'oversized output frame must exit non-zero');
  const frames = harness.frames();
  assert(!frames.some(f => f.type === 'text'), 'oversized text frame must not be written');
  const ended = frames.find(f => f.type === 'ended');
  assert(ended && ended.outcome.kind === 'failed' && ended.outcome.code === 'frame_too_large',
    `expected frame_too_large ended frame, got ${JSON.stringify(frames)}`);
});

test('sync throw and async rejection in scheduled callbacks fail execution cleanly and dispose session', { timeout: 5000 }, async () => {
  // 1. Async rejection in idle timer stopJobs triggers structured failure and disposes session.
  const timers = [];
  const session = makeStubSession({
    stopTask: async () => { throw new Error('async stopTask rejection'); },
  });
  const harness = await runServeInProcess(async () => session, {
    setTimer(fn) {
      const entry = { fn, cleared: false };
      timers.push(entry);
      return entry;
    },
    clearTimer(entry) { if (entry) entry.cleared = true; },
  });
  harness.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'timer-async', plan: { runId: '9007199254740993', cwd: process.cwd(), runtime: 'claude', input: 'hi' } })}\n`);
  await awaitWithTimeout(session.ready, 'session prompt');
  session.emitEvent({ kind: 'task_started', sessionId: session.id, taskId: 'j1', background: true, taskType: 'shell' });
  session.emitEvent({ kind: 'turn_ended', sessionId: session.id, outcome: { kind: 'completed' } });
  const idleTimer = timers.find(entry => !entry.cleared);
  assert(idleTimer, 'expected waiting idle timer');
  idleTimer.fn();
  await awaitWithTimeout(harness.waitDone, 'idle timer async rejection');
  assert.equal(session.disposed, 1);
  const ended1 = harness.frames().find(f => f.type === 'ended');
  assert(ended1 && ended1.outcome.kind === 'failed');

  // 2. Synchronous throw inside a scheduled timer callback is caught by safeSetTimer and disposes session.
  const timers2 = [];
  let failNow = false;
  const session2 = makeStubSession();
  const harness2 = await runServeInProcess(async () => session2, {
    now() {
      if (failNow) throw new Error('timer callback boom');
      return Date.now();
    },
    setTimer(fn) {
      const entry = { fn, cleared: false };
      timers2.push(entry);
      return entry;
    },
    clearTimer(entry) { if (entry) entry.cleared = true; },
  });
  harness2.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'timer-sync', plan: { runId: '9007199254740993', cwd: process.cwd(), runtime: 'claude', input: 'hi' } })}\n`);
  await awaitWithTimeout(session2.ready, 'second session prompt');
  // Trigger Jobs preview timer, then make now() throw synchronously when that timer fires.
  session2.emitEvent({ kind: 'task_started', sessionId: session2.id, taskId: 'j2', background: true, taskType: 'shell' });
  session2.emitEvent({ kind: 'task_updated', sessionId: session2.id, taskId: 'j2', status: 'completed' });
  const previewTimer = timers2.find(entry => !entry.cleared);
  assert(previewTimer, 'expected Jobs preview timer');
  failNow = true;
  previewTimer.fn();
  await awaitWithTimeout(harness2.waitDone, 'Jobs preview timer sync throw');
  assert.equal(session2.disposed, 1);
  assert.notEqual(harness2.exitCode, 0);
  const ended2 = harness2.frames().find(f => f.type === 'ended');
  assert(ended2 && ended2.outcome.kind === 'failed' && ended2.outcome.code === 'callback_failed',
    `expected callback_failed ended frame, got ${JSON.stringify(harness2.frames())}`);
});

for (const response of [{ kind: 'accepted' }, { kind: 'rejected', code: 'runtime_exited', reason: 'app-server exited' }]) {
  test(`pending stop_job allows ended but delays disposal until ${response.kind} result`, { timeout: 5000 }, async () => {
    const requested = Promise.withResolvers(), reply = Promise.withResolvers();
    const calls = [];
    const session = makeStubSession({ stopTask(id) {
      calls.push(id);
      requested.resolve();
      return reply.promise;
    } });
    const harness = await runServeInProcess(async () => session);
    const send = command => harness.input.write(`${JSON.stringify(command)}\n`);
    const emit = fields => session.emitEvent({ sessionId: session.id, ...fields });
    const results = () => harness.frames().filter(f => f.type === 'result' && f.id === 2);
    try {
      send({ type: 'start', id: 1, streamEpoch: 'interrupt', plan: { runId: '1', runtime: 'codex', input: 'hi' } });
      await session.ready;
      emit({ kind: 'task_started', taskId: '3', taskType: 'agent', background: true });
      send({ type: 'stop_job', id: 2, jobId: '3' });
      await requested.promise;
      emit({ kind: 'task_ended', taskId: '3', status: 'cancelled' });
      emit({ kind: 'turn_ended', outcome: { kind: 'completed' } });
      // Let run() enter its finally block while the native RPC is still silent.
      await new Promise(resolve => setImmediate(resolve));
      assert.equal(harness.frames().at(-1).type, 'ended');
      assert.deepEqual(results(), []);
      assert.equal(session.disposed, 0);
      reply.resolve(response);
      await harness.waitDone;
      assert.deepEqual(calls, ['3']);
      assert.deepEqual(results().map(f => f.outcome), [response]);
      assert.deepEqual(harness.frames().filter(f => f.type === 'ended').map(f => f.outcome.kind), ['completed']);
      assert.deepEqual(harness.frames().filter(f => f.type === 'job').map(f => f.job.status), ['RUNNING', 'CANCELLED']);
      assert.equal(session.disposed, 1);
      assert.equal(harness.exitCode, 0);
    } finally {
      reply.resolve(response);
      harness.input.destroy();
      harness.output.destroy();
    }
  });
}

test('async rejection in control result handling fails execution cleanly and disposes session', { timeout: 5000 }, async () => {
  const session = makeStubSession({
    steer: async () => ({ kind: 'accepted' }),
    deliver: async () => ({ landed: 'steered', result: { kind: 'accepted', reason: 'r'.repeat(500) } }),
  });
  const harness = await runServeInProcess(async () => session, { maxOutputBytes: 300 });
  harness.input.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'ctrl-epoch', plan: { runId: '9007199254740993', cwd: process.cwd(), runtime: 'claude', input: 'hi' } })}\n`);
  await awaitWithTimeout(session.ready, 'session prompt');
  harness.input.write(`${JSON.stringify({ type: 'steer', id: 2, requestId: 'req-1', input: 'go' })}\n`);
  await awaitWithTimeout(harness.waitDone, 'oversized control result');
  assert.equal(session.disposed, 1);
  assert.notEqual(harness.exitCode, 0);
  const ended = harness.frames().find(f => f.type === 'ended');
  assert(ended && ended.outcome.kind === 'failed' && ended.outcome.code === 'frame_too_large',
    `expected frame_too_large ended frame, got ${JSON.stringify(harness.frames())}`);
});
