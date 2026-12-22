import assert from 'node:assert/strict';
import { test } from 'node:test';
import { clip, toolFrame, Metrics } from './frames.mjs';
test('tool actions use OAR and previews preserve UTF8 head and tail without binary bodies', () => {
  const frame = toolFrame('claude', { kind: 'tool_call_started', callId: '🙂'.repeat(100), tool: 'Bash', input: JSON.stringify({ command: 'echo hello' }) });
  assert.equal(frame.action.kind, 'run_command');
  assert.equal(frame.action.command, 'echo hello');
  assert(Buffer.byteLength(frame.callId) <= 256);
  const preview = clip('HEAD' + '🙂'.repeat(20000) + 'TAIL', 32768);
  assert(preview.text.startsWith('HEAD') && preview.text.endsWith('TAIL'));
  assert(!preview.text.includes('�'));
  assert(Buffer.byteLength(preview.text) <= 32768);
  const ended = toolFrame('claude', { kind: 'tool_call_ended', callId: 'a', content: [{ type: 'text', text: 'A'.repeat(20000) + 'TAIL' }, { type: 'image', data: 'SECRET' }], result: 'ok' });
  assert(ended.output.text.endsWith('TAIL'));
  assert.equal(ended.output.images, 1);
  assert(!JSON.stringify(ended).includes('SECRET'));
});
test('main-agent usage excludes cache and children; native cost and decode timing remain optional', () => {
  const steps = { metrics: {}, firstContent: 100, now: () => 140 };
  const metrics = new Metrics(steps, { contextUsage: () => ({ value: { tokens: 400, contextWindow: 1000 } }) }, 'pi');
  metrics.event({ kind: 'usage', agentPath: [], usage: { tokens: { input: 150, output: 10, cacheRead: 40, cacheWrite: 10 } } });
  metrics.event({ kind: 'usage', agentPath: ['child'], usage: { tokens: { input: 9999, output: 999 } } });
  metrics.native({ type: 'message_end', message: { role: 'assistant', usage: { cost: { total: 0.125 } } } });
  assert.deepEqual(steps.metrics.usage, { input: 100, output: 10, cacheRead: 40, cacheWrite: 10 });
  assert.deepEqual(steps.metrics.cost, { amount: '0.125', currency: 'USD' });
  assert.equal(steps.metrics.decodeMillis, 40);
  assert.deepEqual(steps.metrics.context, { tokens: 400, window: 1000 });
});
test('Claude cumulative cost is differenced and omitted when child attribution is unknown', () => {
  const steps = { metrics: {} };
  const metrics = new Metrics(steps, {}, 'claude');
  metrics.native({ type: 'result', total_cost_usd: 0.5 });
  assert.equal(steps.metrics.cost.amount, '0.5');
  steps.metrics = {};
  metrics.native({ type: 'result', total_cost_usd: 0.75 });
  assert.equal(steps.metrics.cost.amount, '0.25');
  steps.metrics = {};
  metrics.event({ kind: 'task_started', taskType: 'agent' });
  metrics.native({ type: 'result', total_cost_usd: 1.5 });
  assert.equal(steps.metrics.cost, undefined);
});

test('Claude multi-message costs are omitted rather than assigned to the final message', () => {
  const steps = { metrics: {}, open() {} };
  const metrics = new Metrics(steps, {}, 'claude');
  for (const id of ['one', 'two']) metrics.native({ type: 'assistant', message: { id, usage: { input_tokens: 20, output_tokens: 5 } } });
  metrics.native({ type: 'result', total_cost_usd: 0.25 });
  assert.equal(steps.metrics.cost, undefined);
});

test('unreported token and context fields stay absent', () => {
  const steps = { metrics: {} };
  const metrics = new Metrics(steps, { contextUsage: () => ({ value: null }) }, 'pi');
  metrics.event({ kind: 'usage', usage: { tokens: { input: 100, output: 20 } } });
  assert.equal(steps.metrics.usage, undefined);
  assert.equal(steps.metrics.context, undefined);
});
