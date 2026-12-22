import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Steps } from './steps.mjs';

export function assertOrder(frames) {
  let step = 1, open = false, previous;
  for (const frame of frames) {
    if (['text', 'thinking', 'tool'].includes(frame.type)) {
      assert.equal(frame.step, step);
      open = true;
    } else if (frame.type === 'step') {
      assert.equal(frame.step, step++);
      open = false;
    } else if (['input', 'waiting', 'resumed', 'ended', 'compaction'].includes(frame.type)) {
      assert.equal(open, false, frame.type);
      if (frame.type === 'waiting') assert.equal(previous?.continues, false);
    }
    if (frame.type !== 'job' && frame.type !== 'result') previous = frame;
  }
  assert.equal(open, false);
}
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
