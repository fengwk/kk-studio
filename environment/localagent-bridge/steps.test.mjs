import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Steps } from './steps.mjs';

import { assertOrder } from './test-order.mjs';
function harness() {
  const frames = [], timers = new Map();
  let next = 0;
  const steps = new Steps((type, fields) => frames.push({ type, ...fields }), 'pi', {
    setTimer: fn => { timers.set(++next, fn); return next; }, clearTimer: id => timers.delete(id),
  });
  return { frames, steps, timers };
}
test('native boundary and message identity separate consecutive text-only steps', () => {
  const { steps, frames } = harness();
  steps.text('text', 'one', 'a');
  steps.boundary();
  assert.equal(frames.some(f => f.type === 'step'), false);
  steps.text('text', 'two', 'a');
  steps.text('text', 'three', 'b');
  steps.close(false);
  assert.deepEqual(frames.filter(f => f.type === 'step').map(f => f.continues), [true, true, false]);
  assertOrder(frames);
});
test('text merges until the injected 100ms timer and flushes before tools', () => {
  const { steps, frames, timers } = harness();
  steps.text('text', 'a'); steps.text('text', 'b');
  assert.equal(frames.length, 0);
  [...timers.values()][0]();
  assert.equal(frames[0].text, 'ab');
  steps.text('thinking', 'c');
  steps.tool({ kind: 'tool_call_started', callId: 't', tool: 'read', input: '{}' });
  assert.equal(frames[1].type, 'thinking');
  assert.equal(frames[2].type, 'tool');
  steps.close(false);
  assertOrder(frames);
});
test('step content truncates at 1MiB without imposing an execution budget', () => {
  const { steps, frames } = harness();
  for (let i = 0; i < 20; i++) {
    steps.text('text', '🙂'.repeat(300000));
    steps.close(i < 19);
  }
  assert.equal(frames.filter(f => f.type === 'step' && f.truncated).length, 20);
  assert.equal(frames.filter(f => f.type === 'text').reduce((n, f) => n + Buffer.byteLength(f.text), 0), 20 << 20);
  assert(frames.filter(f => f.type === 'text').every(f => Buffer.byteLength(f.text) <= 16 << 10));
  assertOrder(frames);
});
test('randomized boundaries preserve frame ordering and all tool calls', () => {
  let seed = 110;
  const random = () => { seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0; return seed / 2 ** 32; };
  for (let trial = 0; trial < 100; trial++) {
    const { steps, frames } = harness();
    let calls = 0;
    for (let n = 0; n < 100; n++) {
      steps.text(random() < 0.5 ? 'text' : 'thinking', `fragment${n}`);
      if (random() < 0.4) {
        const callId = `tool${calls++}`;
        steps.tool({ kind: 'tool_call_started', callId, tool: 'bash', input: '{}' });
        steps.tool({ kind: 'tool_call_ended', callId, result: 'ok', content: [] });
      }
      if (random() < 0.3) steps.boundary();
    }
    steps.close(false);
    assertOrder(frames);
    assert.equal(frames.filter(f => f.type === 'tool' && f.state === 'ended').length, calls);
  }
});

test('failed and aborted automatic compactions do not split a step', () => {
  const frames = [];
  const steps = new Steps((type, fields) => frames.push({ type, ...fields }), 'pi');
  steps.text('text', 'before');
  for (const outcome of ['failed', 'aborted']) steps.event({ kind: 'compaction_ended', outcome });
  steps.text('text', 'after');
  steps.close(false);
  assert.equal(steps.compactions, 0);
  assert.deepEqual(frames.map(f => f.type), ['text', 'step']);
  assert.equal(frames[0].text, 'beforeafter');
});

test('automatic compaction stays between steps and does not predict continuation', () => {
  const { steps, frames } = harness();
  steps.text('text', 'before');
  steps.event({ kind: 'compaction_ended', trigger: 'auto', outcome: 'completed' });
  assert.equal(frames.some(f => f.type === 'step'), false);
  steps.text('text', 'after');
  steps.close(false);
  assert.deepEqual(frames.map(f => f.type), ['text', 'step', 'compaction', 'text', 'step']);
  assertOrder(frames);
});

test('pi native turn_end outranks sequential tool execution completion', () => {
  const { steps, frames } = harness();
  for (const callId of ['one', 'two']) {
    steps.tool({ kind: 'tool_call_started', callId, tool: 'read', input: '{}' });
    steps.tool({ kind: 'tool_call_ended', callId, result: 'ok' });
  }
  assert.equal(frames.filter(f => f.type === 'step').length, 0);
  steps.boundary();
  steps.text('text', 'next');
  steps.close(false);
  assert.deepEqual(frames.filter(f => f.type === 'tool').map(f => f.step), [1, 1, 1, 1]);
  assertOrder(frames);
});

test('a new model after a native boundary cannot relabel the previous step', () => {
  const { steps, frames } = harness();
  steps.event({ kind: 'model', model: 'first' }); steps.text('text', 'one'); steps.boundary();
  steps.event({ kind: 'model', model: 'second' }); steps.text('text', 'two'); steps.close(false);
  assert.deepEqual(frames.filter(f => f.type === 'step').map(f => f.model), ['first', 'second']);
});

test('tool input deltas and progress emit no frames while complete input replaces the call', () => {
  const { steps, frames } = harness();
  steps.event({ kind: 'tool_call_input_delta', callId: 'a', delta: '{"command":' });
  steps.event({ kind: 'tool_call_progress', callId: 'a', output: 'partial' });
  assert.equal(frames.length, 0);
  steps.tool({ kind: 'tool_call_started', callId: 'a', tool: 'bash' });
  steps.event({ kind: 'tool_call_input_delta', callId: 'a', delta: '"ls"}' });
  steps.event({ kind: 'tool_call_progress', callId: 'a', outputDelta: 'more' });
  assert.deepEqual(frames.filter(f => f.type === 'tool').map(f => f.state), ['started']);
  steps.tool({ kind: 'tool_call_input', callId: 'a', input: '{"command":"ls"}' });
  let tools = frames.filter(f => f.type === 'tool');
  assert.deepEqual(tools.map(f => f.state), ['started', 'started']);
  assert.equal(tools[1].input, '{"command":"ls"}');
  assert.equal(tools[1].action.kind, 'run_command');
  assert.equal(tools[1].action.command, 'ls');
  steps.tool({ kind: 'tool_call_ended', callId: 'a', result: 'ok', content: [] });
  steps.event({ kind: 'tool_call_input_delta', callId: 'a', delta: ' late' });
  steps.event({ kind: 'tool_call_progress', callId: 'a', outputDelta: 'late' });
  tools = frames.filter(f => f.type === 'tool');
  assert.deepEqual(tools.map(f => f.state), ['started', 'started', 'ended']);
  assert.equal(tools.length, 3);
  assert.equal(tools.at(-1).input, '{"command":"ls"}');
  assert.equal(tools.at(-1).action.command, 'ls');
  assert.equal(tools.at(-1).output.text, '');
});

test('tool input replacement does not charge cumulative snapshots as new content', () => {
  const { steps, frames } = harness();
  steps.tool({ kind: 'tool_call_started', callId: 'a', tool: 'read', input: '{}' });
  for (let n = 1; n <= 2000; n++) steps.tool({ kind: 'tool_call_input', callId: 'a', input: 'x'.repeat(n) });
  steps.close(false);
  assert.equal(frames.at(-1).truncated, undefined);
  assert.equal(frames.at(-2).input.length, 2000);
});

test('oversized extracted actions cannot bypass the single-step content budget', () => {
  const frames = [];
  const steps = new Steps((type, fields) => frames.push({ type, ...fields }), 'claude');
  steps.tool({ kind: 'tool_call_started', callId: 'a', tool: 'Bash', input: JSON.stringify({ command: 'x'.repeat(2 << 20) }) });
  steps.close(false);
  assert.deepEqual(frames[0].action, { kind: 'run_command' });
  assert.equal(frames.at(-1).truncated, true);
  assert(Buffer.byteLength(frames[0].input) <= 32 << 10);
});
