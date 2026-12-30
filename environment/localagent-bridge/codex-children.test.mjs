import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Jobs } from './jobs.mjs';
import { CodexChildren } from './codex-children.mjs';

function setup() {
  const frames = [], titles = [], timers = new Map();
  let next = 0;
  const clock = { graceMillis: 50, setTimer: fn => { timers.set(++next, fn); return next; }, clearTimer: id => timers.delete(id) };
  const jobs = new Jobs((_, frame) => frames.push(frame.job), { stoppable: true, ...clock });
  const children = new CodexChildren({ rootId: 'root', jobs, onTitle: (id, title) => titles.push([id, title]), ...clock });
  const spawn = id => {
    children.native('item/completed', { item: { type: 'collabAgentToolCall', id: `call-${id}`, tool: 'spawnAgent', prompt: `Do ${id}`, receiverThreadIds: [id], agentsStates: { [id]: { status: 'pendingInit' } } } });
    children.event({ kind: 'session_linked', sessionId: 'root', parent: 'root', child: id });
  };
  const child = (id, kind, fields = {}) => children.event({ kind, sessionId: id, ...fields });
  return { frames, titles, timers, jobs, children, spawn, child };
}

test('a child still running when the root turn ends becomes a job until its own turn ends', () => {
  const { frames, titles, jobs, children, spawn, child } = setup();
  spawn('a');
  assert.deepEqual(titles, [['a', 'Do a']]);
  child('a', 'turn_active');
  assert.deepEqual(frames, []);
  children.rootEnded();
  assert.partialDeepStrictEqual(jobs.live, [{ jobId: 'a', kind: 'SUBAGENT', title: 'Do a', callId: 'call-a', status: 'RUNNING', stoppable: false }]);
  child('a', 'text_delta', { text: 'Looking' });
  child('a', 'tool_call_started', { callId: 'x' });
  child('a', 'text_delta', { text: 'Done' });
  child('a', 'turn_ended', { outcome: { kind: 'completed' } });
  assert.equal(jobs.live.length, 0);
  assert.partialDeepStrictEqual(frames.at(-1), { jobId: 'a', status: 'COMPLETED', report: 'Done' });
});

test('a child the root waited for or closed adds no job', () => {
  const { frames, children, spawn, child } = setup();
  spawn('waited');
  child('waited', 'turn_active');
  child('waited', 'turn_ended', { outcome: { kind: 'completed' } });
  spawn('closed');
  child('closed', 'turn_active');
  children.native('item/completed', { item: { type: 'collabAgentToolCall', id: 'c', tool: 'closeAgent', receiverThreadIds: ['closed'], agentsStates: { closed: { status: 'shutdown' } } } });
  children.rootEnded();
  assert.deepEqual(frames, []);
});

test('a linked child holds the process only for the grace period unless its turn starts', () => {
  const { timers, jobs, children, spawn, child } = setup();
  spawn('never');
  spawn('late');
  children.rootEnded();
  assert.equal(jobs.live.length, 2);
  child('late', 'turn_active');
  assert.equal(timers.size, 1);
  [...timers.values()][0]();
  assert.deepEqual(jobs.live.map(job => job.jobId), ['late']);
  assert.equal(jobs.terminal.get('never').status, 'UNKNOWN');
});

test('native task events own the same child identity', () => {
  const { frames, timers, jobs, children, spawn, child } = setup();
  spawn('v2');
  const started = { kind: 'task_started', sessionId: 'root', taskId: 'v2', taskType: 'agent', background: true, description: '/root/v2' };
  jobs.event(started);
  children.event(started);
  spawn('v2');
  child('v2', 'turn_active');
  children.rootEnded();
  child('v2', 'turn_ended', { outcome: { kind: 'completed' } });
  assert.equal(timers.size, 0);
  assert.equal(frames.length, 1);
  assert.equal(jobs.live[0].stoppable, true);
});

test('large child deltas keep a bounded UTF-8 preview and restart with a fresh report', () => {
  const { children, spawn, child, frames } = setup();
  spawn('1');
  child('1', 'turn_active');
  children.rootEnded();
  child('1', 'text_delta', { text: '首' + '中'.repeat(6000) });
  child('1', 'text_delta', { text: '中'.repeat(20000) + '尾' });
  child('1', 'text_delta', { text: 'outside the original window' });
  assert.ok(Buffer.byteLength(children.children.get('1').text) <= 16 << 10);
  child('1', 'turn_ended', { outcome: { kind: 'completed' } });
  assert.equal(children.children.get('1').text, '');
  child('1', 'turn_active');
  child('1', 'text_delta', { text: '新' });
  child('1', 'turn_ended', { outcome: { kind: 'completed' } });
  const half = '中'.repeat(2729);
  assert.deepEqual(frames.map(f => [f.status, f.report]), [
    ['RUNNING', undefined], ['COMPLETED', `首${half}${half}尾`], ['RUNNING', undefined], ['COMPLETED', '新'],
  ]);
});

test('waited children retain no body after completion or late text', () => {
  const { children, spawn, child, frames } = setup();
  const retained = () => [...children.children.values()].reduce((sum, c) => sum + Buffer.byteLength(c.text), 0);
  for (let i = 1; i <= 64; i++) {
    const id = String(i);
    spawn(id);
    child(id, 'turn_active');
    child(id, 'text_delta', { text: '中'.repeat(20000) });
    child(id, 'turn_ended', { outcome: { kind: 'completed' } });
  }
  assert.equal(retained(), 0);
  child('1', 'text_delta', { text: '迟' });
  assert.equal(retained(), 0);
  children.rootEnded();
  assert.deepEqual(frames, []);
});

test('a finished child that starts another turn runs again', () => {
  const { jobs, children, spawn, child } = setup();
  spawn('a');
  child('a', 'turn_active');
  children.rootEnded();
  child('a', 'turn_ended', { outcome: { kind: 'failed', message: 'boom' } });
  assert.equal(jobs.terminal.get('a').status, 'FAILED');
  child('a', 'turn_active');
  assert.equal(jobs.live[0].status, 'RUNNING');
  child('a', 'turn_ended', { outcome: { kind: 'aborted' } });
  assert.equal(jobs.terminal.get('a').status, 'CANCELLED');
});
