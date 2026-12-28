import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Approvals } from './approvals.mjs';
import { control } from './controls.mjs';
import { Convergence } from './convergence.mjs';

function setup(answer = async () => ({ kind: 'answered' }), runtime = 'codex') {
  const frames = [], answers = [];
  const session = { id: 'root', answerApproval: async (id, decision) => { answers.push([id, decision]); return answer(id, decision); } };
  const approvals = new Approvals({ session, runtime, emit: (type, fields) => frames.push({ type, ...fields }) });
  const ask = (id, type, native, lane = {}) => approvals.request({ id, sessionId: 'root', agentPath: [], body: { kind: 'native', type, native }, ...lane });
  return { frames, answers, session, approvals, ask };
}
const command = (itemId, fields = {}) => ['item/commandExecution/requestApproval', { itemId, command: 'rm x', reason: 'Needs access', ...fields }];

test('a file change approval shows the changes of the tool call it names', () => {
  const { frames, approvals, ask } = setup();
  const changes = JSON.stringify([{ path: 'a.txt', kind: 'add', diff: 'hi' }]);
  approvals.event({ kind: 'tool_call_started', sessionId: 'root', agentPath: [], callId: 'item', tool: 'fileChange', input: changes });
  assert.equal(ask('7', 'item/fileChange/requestApproval', { itemId: 'item', reason: 'Outside workspace' }), true);
  assert.partialDeepStrictEqual(frames[0], { type: 'approval', requestId: 'approval-1', callId: 'item', tool: 'fileChange', input: changes, reason: 'Outside workspace', subagent: false });
});

test('a request reported on the root lane belongs to the subagent whose tool call it names', () => {
  const { frames, approvals, ask } = setup();
  approvals.event({ kind: 'tool_call_started', callId: 'item', tool: 'commandExecution', input: 'rm x', sessionId: 'root', agentPath: ['agent-call'] });
  ask('7', ...command('item'));
  assert.equal(frames[0].subagent, true);
});

test('a reason that repeats the command description is left out', () => {
  const { frames, approvals, ask } = setup(undefined, 'claude');
  approvals.event({ kind: 'tool_call_started', sessionId: 'root', agentPath: [], callId: 'item', tool: 'Bash', input: JSON.stringify({ command: 'ls', description: 'List files' }) });
  ask('7', 'can_use_tool', { request: { tool_name: 'Bash', tool_use_id: 'item', input: { command: 'ls', description: 'List files' }, description: 'List files' } });
  assert.equal(frames[0]?.action.description, 'List files');
  assert.equal('reason' in frames[0], false);
});

test('extra permissions are shown as requested instead of as the tool call', () => {
  const { frames, approvals, ask } = setup();
  approvals.event({ kind: 'tool_call_started', sessionId: 'root', agentPath: [], callId: 'item', tool: 'commandExecution', input: 'curl x' });
  ask('7', 'item/permissions/requestApproval', { itemId: 'item', permissions: { network: { enabled: true } } });
  assert.equal(frames[0].tool, 'permissions');
  assert.deepEqual(JSON.parse(frames[0].input), { network: { enabled: true } });
});

test('concurrent root and subagent approvals settle independently and a repeated decision cannot reach a reused native ID', async () => {
  const { frames, answers, approvals, ask } = setup();
  ask('1', ...command('a'));
  ask('2', ...command('b'), { sessionId: 'child' });
  assert.deepEqual(frames.map(frame => frame.subagent), [false, true]);
  assert.deepEqual(await approvals.decide({ requestId: 'approval-2', decision: 'deny', reason: 'No' }), { kind: 'accepted' });
  assert.deepEqual(answers, [['2', { kind: 'reject', reason: 'No' }]]);
  ask('2', ...command('c'));
  assert.deepEqual(await approvals.decide({ requestId: 'approval-2', decision: 'allow' }), { kind: 'rejected', code: 'not_pending' });
  assert.equal(answers.length, 1);
  assert.equal(approvals.size, 2);
});

test('withdrawn requests close, unsupported decisions stay pending and denial falls back to cancellation', async () => {
  const { frames, answers, approvals, ask } = setup(async (_, decision) => decision.kind === 'cancel' ? { kind: 'answered' } : { kind: 'rejected', code: 'unsupported', reason: 'ambiguous' });
  ask('1', ...command('a'));
  ask('2', ...command('b'));
  assert.partialDeepStrictEqual(await approvals.decide({ requestId: 'approval-1', decision: 'allow' }), { kind: 'rejected', code: 'unsupported' });
  assert.equal(approvals.size, 2);
  assert.deepEqual(await approvals.decide({ requestId: 'approval-1', decision: 'deny' }), { kind: 'accepted' });
  assert.deepEqual(answers.map(([, decision]) => decision.kind), ['allow_once', 'reject', 'cancel']);
  approvals.event({ kind: 'app_request_cancelled', requestId: '2' });
  assert.deepEqual(frames.slice(2), [{ type: 'approval_closed', requestId: 'approval-1', outcome: 'denied' }, { type: 'approval_closed', requestId: 'approval-2', outcome: 'withdrawn' }]);
});

test('native questions and malformed decisions never become approvals', async () => {
  const { frames, answers, session, approvals, ask } = setup(undefined, 'claude');
  assert.equal(ask('q', 'can_use_tool', { request: { tool_name: 'AskUserQuestion', input: { questions: [{ question: 'Which?', header: 'H', options: [{ label: 'A', description: 'a' }, { label: 'B', description: 'b' }], multiSelect: false }] } } }), false);
  ask('t', 'can_use_tool', { request: { tool_name: 'Bash', tool_use_id: 'c', input: { command: 'ls' } } });
  assert.partialDeepStrictEqual(frames, [{ type: 'approval', tool: 'Bash', callId: 'c', action: { command: 'ls' } }]);
  const reply = await control({ type: 'approve', requestId: 'approval-1', decision: 'maybe' }, { session, approvals });
  assert.partialDeepStrictEqual(reply, { kind: 'rejected', code: 'invalid_input' });
  assert.deepEqual(answers, []);
});

test('a background task waiting for a decision has no idle deadline', () => {
  const timers = [];
  const approvals = { size: 1 };
  const state = new Convergence({ emit() {}, finish() {}, approvals, steps: { boundary() {}, close() {}, deliveries: new Set() },
    jobs: { active: new Map([['a', {}]]) }, setTimer: fn => timers.push(fn), clearTimer() {} });
  state.end({ kind: 'completed' });
  assert.equal(timers.length, 0);
  approvals.size = 0;
  state.touch();
  assert.equal(timers.length, 1);
});
