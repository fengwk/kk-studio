import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Jobs } from './jobs.mjs';
import { callId } from './frames.mjs';

test('job titles and activity become one bounded line', () => {
  const frames = [];
  const jobs = new Jobs((_, frame) => frames.push(frame.job));
  const started = description => { jobs.event({ kind: 'task_started', taskId: `task-${frames.length}`, taskType: 'shell', background: true, description }); return frames.at(-1); };
  assert.equal(started(`cat <<EOF\n${'x'.repeat(300)}`).title, `cat <<EOF ${'x'.repeat(190)}`);
  assert.equal(started(' \n\t ').title, 'task-1');
  assert.equal(started('\u001f').title, 'task-2');
  jobs.event({ kind: 'task_updated', taskId: 'task-2', description: `Reading\n${'y'.repeat(300)}` });
  assert.equal(frames.at(-1).activity, `Reading ${'y'.repeat(192)}`);
});
test('task facts and pi structured receipts update complete job snapshots without reading text', () => {
  const frames = [], receipts = [];
  const jobs = new Jobs((_, frame) => frames.push(frame.job), { stoppable: true, onReceipt: id => receipts.push(id) });
  jobs.event({ kind: 'task_started', taskId: 'a', taskType: 'agent', background: true, description: 'First' });
  jobs.event({ kind: 'task_updated', taskId: 'a', description: 'Reading' });
  assert.equal(jobs.active.get('a').activity, 'Reading');
  jobs.event({ kind: 'task_ended', taskId: 'a', status: 'stopped' });
  assert.deepEqual(receipts, []);
  jobs.native({ type: 'tool_execution_end', toolCallId: 'call', result: { details: { job: { id: 'pi', kind: 'subagent', summary: 'Second' } } } });
  assert.equal(jobs.active.get('pi').stoppable, false);
  jobs.snapshot({ method: 'setStatus', statusKey: 'pi-base:jobs', statusText: JSON.stringify({ v: 1, jobs: [{ id: 'pi', kind: 'subagent', status: 'running', turns: 4, toolCalls: 5, activity: 'Test', model: 'm' }] }) });
  assert.equal(jobs.active.get('pi').turns, 4);
  jobs.native({ type: 'message_end', message: { role: 'custom', customType: 'pi-base-job-result', details: { jobs: [{ id: 'pi', outcome: 'completed', report: 'OK' }] } } });
  assert.deepEqual(receipts, ['pi']);
  jobs.native({ type: 'message_end', message: { content: 'job id=guessed completed' } });
  assert.equal(jobs.terminal.size, 2);
  assert.equal(jobs.live.length, 0);
  assert.equal(frames.at(-1).report, 'OK');
});
test('endedJobIds are cancellation facts and malformed activity snapshots diagnose once atomically', () => {
  const receipts = [], diagnostics = [];
  const timers = [];
  const jobs = new Jobs(() => {}, { onReceipt: id => receipts.push(id), setTimer: fn => { timers.push(fn); return timers.length; }, clearTimer() {} });
  jobs.native({ type: 'tool_execution_end', result: { details: { job: { id: 'a', kind: 'shell' } } } });
  jobs.native({ type: 'tool_execution_end', result: { details: { endedJobIds: ['a'], outcomes: { a: 'cancelled' } } } });
  timers[0]();
  assert.equal(jobs.terminal.get('a').status, 'CANCELLED');
  assert.deepEqual(receipts, []);
  for (const statusText of ['{', 'x'.repeat(8193), JSON.stringify({ v: 1, jobs: [{ id: 'bad', kind: 'shell', status: 'running', turns: -1 }] })]) jobs.snapshot({ method: 'setStatus', statusKey: 'pi-base:jobs', statusText }, line => diagnostics.push(line));
  assert.equal(diagnostics.length, 1);
  assert.equal(jobs.active.has('bad'), false);
});

test('foreground tasks promoted to background retain native identity and can resume after completion', () => {
  const jobs = new Jobs(() => {}, { stoppable: true });
  jobs.event({ kind: 'task_started', taskId: 'promoted', taskType: 'shell', toolCallId: 'call', background: false, description: 'Shell' });
  assert.equal(jobs.live.length, 0);
  jobs.event({ kind: 'task_updated', taskId: 'promoted', background: true, status: 'running' });
  assert.equal(jobs.live[0].kind, 'SHELL');
  assert.equal(jobs.live[0].callId, 'call');
  jobs.event({ kind: 'task_ended', taskId: 'promoted', status: 'completed' });
  jobs.event({ kind: 'task_updated', taskId: 'promoted', status: 'running' });
  assert.equal(jobs.live[0].stoppable, true);
});

test('foreground churn retains only bounded promotion metadata and reserves live finalization at capacity', () => {
  const jobs = new Jobs(() => {});
  jobs.update('live', {});
  const text = 'x'.repeat(100000);
  for (let i = 0; i < 65535; i++) {
    jobs.event({ kind: 'task_started', taskId: `f${i}`, background: false, output: text, summary: text, error: text, extra: text });
  }
  assert.equal(jobs.foreground.size, 1024);
  assert.equal(jobs.expired.size, 65535 - 1024);
  assert.deepEqual(jobs.foreground.get('f65534'), { background: false });
  // Non-promoting late updates for evicted foreground metadata are ignored without throwing,
  // while new identities recycle the oldest expiry marker at the 65536 budget.
  jobs.event({ kind: 'task_updated', taskId: 'f0', description: 'late' });
  assert.equal(jobs.active.has('f0'), false);
  assert.doesNotThrow(() => jobs.update('overflow', {}));
  assert.equal(jobs.active.has('overflow'), true);
  assert.equal(jobs.active.size + jobs.foreground.size + jobs.terminal.size + jobs.expired.size <= 65536, true);
  jobs.event({ kind: 'task_updated', taskId: 'f65534', description: text, model: text, toolCallId: text });
  const fact = jobs.foreground.get('f65534');
  assert.equal(fact.title.length, 200);
  assert.equal(fact.model.length, 8192);
  assert.equal(fact.callId, callId(text));
  jobs.event({ kind: 'task_updated', taskId: 'f65534', background: true });
  assert(!jobs.foreground.has('f65534'));
  assert.deepEqual(jobs.live.map(j => j.jobId), ['live', 'overflow', 'f65534']);
  for (const j of jobs.live) jobs.update(j.jobId, { status: 'UNKNOWN' });
  assert.equal(jobs.terminal.size, 3);
  jobs.dispose();
  for (const map of [jobs.active, jobs.terminal, jobs.foreground, jobs.expired, jobs.order]) assert.equal(map.size, 0);
});

test('terminal eviction never replays late native results or snapshots and never removes pending jobs', () => {
  const { jobs, event, frames, receipts, timers } = tracked();
  const text = 'x'.repeat(100000);
  event('task_started');
  event('task_updated', { status: 'failed', description: text, output: text, error: text });
  const preview = jobs.pending.get('a').fields;
  assert.equal(preview.report.length, 16384);
  assert.equal(preview.error.length, 16384);
  assert.equal(preview.activity.length, 200);
  for (let i = 0; i < 4096; i++) jobs.update(`j${i}`, { status: 'COMPLETED', report: 'done', error: 'error' });
  assert.equal(jobs.terminal.size, 1024);
  assert.equal(jobs.order.size, 1025);
  assert(!jobs.terminal.has('j0'));
  assert(!('report' in jobs.terminal.get('j4095')) && !('error' in jobs.terminal.get('j4095')));
  jobs.native({ type: 'entry_appended', entry: { customType: 'pi-base-job-result', details: { jobs: [{ id: 'j0', outcome: 'completed' }] } } });
  jobs.snapshot({ method: 'setStatus', statusKey: 'pi-base:jobs', statusText: JSON.stringify({ v: 1, jobs: [{ id: 'j0', kind: 'shell', status: 'running' }] }) });
  jobs.preview('j0', { status: 'FAILED' });
  // Non-restart late updates for an evicted terminal identity are ignored without throwing.
  event('task_updated', { taskId: 'j0', description: 'late' });
  assert.equal(frames.length, 4097);
  assert.equal(receipts.length, 4096);
  assert.equal(timers.size, 1);
  jobs.update('later', {});
  event('task_updated', { taskId: 'j4095', status: 'running' });
  assert.deepEqual(jobs.live.map(j => j.jobId), ['a', 'j4095', 'later']);
  jobs.flushPending();
  assert.equal(frames.at(-1).status, 'FAILED');
  assert.equal(timers.size, 0);
});

function tracked() {
  const frames = [], receipts = [], timers = new Map(); let id = 0, now = 0;
  const jobs = new Jobs((_, f) => frames.push(f.job), { stoppable: true, now: () => ++now, onReceipt: id => receipts.push(id), setTimer: fn => { timers.set(++id, fn); return id; }, clearTimer: id => timers.delete(id) });
  const event = (kind, fields = {}) => jobs.event({ kind, taskId: 'a', background: true, taskType: 'shell', ...fields });
  return { jobs, frames, receipts, timers, event };
}
test('Claude terminal preview waits for the unique notification with summary', () => {
  const { jobs, frames, receipts, event } = tracked();
  event('task_started'); event('task_updated', { status: 'completed' });
  assert.equal(jobs.live.length, 1); assert.equal(frames.length, 1);
  event('task_ended', { status: 'completed', summary: 'report' });
  event('task_ended', { status: 'completed', summary: 'duplicate' });
  event('task_updated', { description: 'late' });
  assert.equal(frames.length, 2); assert.equal(frames.at(-1).report, 'report'); assert.deepEqual(receipts, ['a']);
});
test('terminal preview expires and stop or exit honors the native outcome', () => {
  for (const status of [undefined, 'CANCELLED', 'UNKNOWN', 'TIMED_OUT']) {
    const { jobs, frames, timers, event } = tracked();
    event('task_started'); event('task_updated', { status: 'failed', error: 'native error' });
    assert.equal(frames.length, 1);
    if (status) jobs.update('a', { status }, false); else [...timers.values()][0]();
    assert.equal(frames.at(-1).status, 'FAILED'); assert.equal(frames.at(-1).error, 'native error');
    assert.equal(timers.size, 0);
  }
});
test('evicted foreground background promotion and evicted terminal restart complete with one receipt', () => {
  const receipts = [], frames = [];
  const jobs = new Jobs((_, frame) => frames.push(frame.job), { onReceipt: id => receipts.push(id) });
  for (let i = 0; i <= 1024; i++) jobs.event({ kind: 'task_started', taskId: `f${i}`, background: false });
  assert.equal(jobs.expired.get('f0'), 'foreground');
  // OAR is_backgrounded patch carries only background:true without status.
  jobs.event({ kind: 'task_updated', taskId: 'f0', background: true });
  assert.equal(jobs.active.get('f0')?.status, 'RUNNING');
  jobs.event({ kind: 'task_ended', taskId: 'f0', status: 'completed', summary: 'done' });
  jobs.event({ kind: 'task_ended', taskId: 'f0', status: 'completed', summary: 'duplicate' });
  assert.deepEqual(receipts, ['f0']);
  assert.equal(frames.filter(f => f.jobId === 'f0' && f.status === 'COMPLETED').length, 1);

  jobs.update('t', { status: 'COMPLETED' });
  for (let i = 0; i <= 1024; i++) jobs.update(`term-${i}`, { status: 'CANCELLED' });
  assert.equal(jobs.expired.get('t'), 'terminal');
  jobs.event({ kind: 'task_updated', taskId: 't', status: 'running' });
  assert.equal(jobs.active.get('t')?.status, 'RUNNING');
  jobs.event({ kind: 'task_ended', taskId: 't', status: 'completed', summary: 'second' });
  assert.equal(receipts.filter(id => id === 't').length, 2);
  assert.equal(frames.filter(f => f.jobId === 't' && f.status === 'COMPLETED').length, 2);
});

test('a reopened evicted foreground task stays foreground until it is promoted', () => {
  const receipts = [], frames = [];
  const jobs = new Jobs((_, frame) => frames.push(frame.job), { onReceipt: id => receipts.push(id) });
  for (let i = 0; i <= 1024; i++) jobs.event({ kind: 'task_started', taskId: `f${i}`, background: false });
  assert.equal(jobs.expired.get('f0'), 'foreground');
  jobs.event({ kind: 'task_updated', taskId: 'f0', status: 'running' });
  assert(jobs.foreground.has('f0') && !jobs.expired.has('f0'));
  jobs.event({ kind: 'task_ended', taskId: 'f0', status: 'completed' });
  assert.deepEqual([jobs.live, frames, receipts], [[], [], []]);
});

test('pi duplicate routes and native stopped after cancellation cannot emit again', () => {
  const { jobs, frames, receipts, event } = tracked();
  const details = { jobs: [{ id: 'a', outcome: 'completed', report: 'done' }] };
  for (const type of ['message_end', 'entry_appended']) jobs.native({ type, [type === 'message_end' ? 'message' : 'entry']: { customType: 'pi-base-job-result', details } });
  assert.equal(frames.length, 1); assert.deepEqual(receipts, ['a']);
  jobs.update('b', { status: 'CANCELLED' }, false);
  jobs.event({ kind: 'task_ended', taskId: 'b', status: 'stopped' });
  assert.equal(frames.length, 2);
  event('task_updated', { status: 'running' });
  assert.equal(frames.at(-1).status, 'RUNNING'); assert.equal(frames.at(-1).report, undefined);
  event('task_ended', { status: 'completed' });
  assert.equal(frames.filter(f => f.jobId === 'a' && f.status === 'COMPLETED').length, 2);
});
test('pi ended IDs can precede the queued report and dispose clears preview timers', () => {
  const { jobs, frames, timers } = tracked();
  jobs.native({ type: 'tool_execution_end', result: { details: { endedJobIds: ['a'], outcomes: { a: 'timed_out' } } } });
  assert.equal(frames.length, 0);
  jobs.native({ type: 'message_end', message: { customType: 'pi-base-job-result', details: { jobs: [{ id: 'a', outcome: 'timed_out', report: 'report' }] } } });
  assert.equal(frames.length, 1); assert.equal(frames[0].report, 'report');
  jobs.event({ kind: 'task_started', taskId: 'b', background: true });
  jobs.event({ kind: 'task_updated', taskId: 'b', status: 'completed' });
  jobs.dispose(); assert.equal(timers.size, 0);
});

test('explicit restart clears previous run facts and uses a fresh start time', () => {
  const { jobs, event, frames, receipts } = tracked();
  event('task_started'); jobs.update('a', { activity: 'old', turns: 9, toolCalls: 8 });
  event('task_ended', { status: 'failed', summary: 'old report', error: 'old error' });
  const startedAt = frames.at(-1).startedAt;
  event('task_updated', { status: 'paused' });
  for (const key of ['report', 'error', 'activity', 'turns', 'toolCalls']) assert.equal(frames.at(-1)[key], undefined);
  assert.notEqual(frames.at(-1).startedAt, startedAt);
  event('task_ended', { status: 'completed', summary: 'new report' });
  assert.deepEqual(receipts, ['a', 'a']);
});

test('task and native job frames share the bounded tool call identity', () => {
  const frames = [];
  const jobs = new Jobs((_, frame) => frames.push(frame.job));
  const long = 'call_x|fc_' + 'a'.repeat(400);
  jobs.event({ kind: 'task_started', taskId: 'task', taskType: 'agent', background: true, toolCallId: long, description: 'Task' });
  assert.equal(frames.at(-1).callId, callId(long));
  assert(Buffer.byteLength(frames.at(-1).callId) <= 256);
  jobs.native({ type: 'tool_execution_end', toolCallId: long, result: { details: { job: { id: 'native', kind: 'shell', summary: 'Sleep' } } } });
  assert.equal(frames.find(frame => frame.jobId === 'native').callId, callId(long));
});
