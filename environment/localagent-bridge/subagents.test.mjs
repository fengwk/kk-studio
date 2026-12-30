import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Subagents } from './subagents.mjs';

function setup(runtime = 'claude') {
  const frames = [], timers = new Map();
  let next = 0, seq = 0;
  const subagents = new Subagents({ rootId: 'root', runtime, emit: (type, frame) => frames.push({ type, ...JSON.parse(JSON.stringify(frame)) }),
    setTimer: fn => { timers.set(++next, fn); return next; }, clearTimer: id => timers.delete(id) });
  const event = (kind, fields = {}) => subagents.event({ kind, sessionId: 'root', agentPath: [], seq: ++seq, ...fields });
  const items = id => frames.filter(f => f.type === 'subagent_item' && f.subagentId === id);
  const last = id => frames.findLast(f => f.type === 'subagent' && f.subagentId === id);
  return { frames, timers, subagents, event, items, last };
}

test('a Claude subagent is announced with its first content and follows its task', () => {
  const { frames, event, items, last } = setup();
  event('tool_call_started', { callId: 'spawn', tool: 'Agent' });
  event('task_started', { taskId: 't', taskType: 'agent', toolCallId: 'spawn', childAgentPath: ['spawn'], description: 'Read\nfiles' });
  assert.deepEqual(frames, []);
  const agentPath = ['spawn'];
  event('reasoning', { agentPath, content: { kind: 'text', text: 'hm' } });
  event('text_delta', { agentPath, text: 'Look' });
  event('text_delta', { agentPath, text: 'ing' });
  event('tool_call_started', { agentPath, callId: 'read', tool: 'Read', input: '{"file_path":"/a"}' });
  event('tool_call_ended', { agentPath, callId: 'read', result: 'ok', content: 'A' });
  event('task_ended', { taskId: 't', status: 'completed' });

  assert.deepEqual(frames[0], { type: 'subagent', subagentId: 'spawn', callId: 'spawn', title: 'Read files', status: 'RUNNING' });
  const [thinking, text, started, ended] = items('spawn');
  assert.partialDeepStrictEqual([thinking, text], [{ index: 0, kind: 'thinking', text: 'hm' }, { index: 1, kind: 'text', text: 'Looking' }]);
  assert.partialDeepStrictEqual([started, ended], [{ index: 2, kind: 'tool', tool: { callId: 'read', state: 'started' } },
    { index: 2, tool: { state: 'ended', tool: 'Read', input: '{"file_path":"/a"}', result: 'ok', output: { text: 'A' } } }]);
  assert.equal(last('spawn').status, 'COMPLETED');
});

test('nested and parallel subagents stay apart', () => {
  const { event, items, last } = setup();
  event('text_delta', { agentPath: ['a'], text: 'A' });
  event('text_delta', { agentPath: ['b'], text: 'B' });
  event('text_delta', { agentPath: ['a', 'c'], text: 'C' });
  event('tool_call_started', { agentPath: ['a'], callId: 'x', tool: 'Bash' });
  event('tool_call_started', { agentPath: ['a', 'c'], callId: 'y', tool: 'Bash' });
  assert.deepEqual(items('a').map(i => i.text ?? i.tool.callId), ['A', 'x']);
  assert.deepEqual(items('a/c').map(i => i.text ?? i.tool.callId), ['C', 'y']);
  assert.partialDeepStrictEqual(last('a/c'), { parentId: 'a', callId: 'c' });
  assert.deepEqual(items('b'), []);
});

test('a child session takes its call from the linking frame, whichever event comes first', () => {
  for (const linkFirst of [true, false]) {
    const { event, last } = setup('codex');
    const both = [['session_linked', { parent: 'root', child: 'child', seq: 90 }], ['tool_call_ended', { callId: 'spawn', seq: 90 }]];
    for (const args of linkFirst ? both : both.toReversed()) event(...args);
    event('tool_call_started', { callId: 'other', tool: 'shell' });
    event('turn_active', { sessionId: 'child' });
    event('tool_call_started', { sessionId: 'child', callId: 'x', tool: 'shell' });
    event('turn_ended', { sessionId: 'child', outcome: { kind: 'failed' } });
    assert.deepEqual(last('child'), { type: 'subagent', subagentId: 'child', callId: 'spawn', status: 'FAILED' });
  }
});

test('text is sent in bounded batches', () => {
  const { timers, event, items } = setup();
  event('text_delta', { agentPath: ['a'], text: 'one' });
  assert.deepEqual(items('a'), []);
  for (const fire of [...timers.values()]) fire();
  assert.deepEqual(items('a').map(i => i.text), ['one']);
  event('text_delta', { agentPath: ['a'], text: '界'.repeat(6000) });
  assert(items('a').every(i => Buffer.byteLength(i.text) <= 8192));
  assert.equal(items('a').map(i => i.text).join(''), `one${'界'.repeat(6000)}`);
});

test('first announcements after 4 MiB still count toward 64 agents without blocking final status', () => {
  const { frames, event, last } = setup();
  for (let i = 0; i < 4; i++) event('text_delta', { sessionId: `s${i}`, text: 'x'.repeat(1 << 20) });
  for (let i = 4; i < 74; i++) event('text_delta', { sessionId: `s${i}`, text: 'y'.repeat(8192) });
  for (const sessionId of ['s0', 's63', 's64']) event('turn_ended', { sessionId, outcome: { kind: 'completed' } });
  assert.equal(new Set(frames.filter(f => f.type === 'subagent').map(f => f.subagentId)).size, 64);
  assert.equal(last('s0').status, 'COMPLETED');
  assert.partialDeepStrictEqual(last('s63'), { status: 'COMPLETED', truncated: true });
  assert.equal(last('s64'), undefined);
});

test('limits stop the content once and keep the status', () => {
  const { event, items, last } = setup();
  const agentPath = ['a'];
  for (let i = 0; i < 200; i++) event('tool_call_ended', { agentPath, callId: `c${i}`, tool: 'Read', result: 'ok', content: 'x'.repeat(20000) });
  const kept = items('a');
  assert(kept.length > 100 && kept.length < 130);
  assert(kept.every(i => i.tool.output.truncated && i.tool.output.bytes === 20000 && i.tool.output.text.length <= 8192));
  assert.partialDeepStrictEqual(last('a'), { status: 'RUNNING', truncated: true });
  event('task_started', { taskId: 't', childAgentPath: agentPath });
  event('task_ended', { taskId: 't', status: 'failed' });
  assert.partialDeepStrictEqual(last('a'), { status: 'FAILED', truncated: true });
  for (let i = 0; i < 70; i++) event('text_delta', { agentPath: [`n${i}`], text: 'x'.repeat(9000) });
  assert.notEqual(last('n62'), undefined);
  assert.equal(last('n63'), undefined);
});

test('finishing sends pending text and closes what never reported an end', () => {
  const { subagents, event, items, last } = setup();
  event('text_delta', { agentPath: ['a'], text: 'tail' });
  subagents.finish(false);
  assert.equal(items('a')[0].text, 'tail');
  assert.equal(last('a').status, 'UNKNOWN');
});
