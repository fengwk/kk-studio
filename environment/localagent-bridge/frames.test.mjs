import assert from 'node:assert/strict';
import { test } from 'node:test';
import { boundedName, clip, outcomeOf, toolFrame, Metrics } from './frames.mjs';
import { encodeFrame } from './protocol.mjs';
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

test('tool frames map OAR file change kind to the required status field', () => {
  const changes = [
    { path: 'a.txt', kind: 'added' },
    { path: 'b.txt', kind: 'modified', moveTo: 'c.txt' },
    { path: 'd.txt', kind: 'deleted' },
    { path: 'e.txt', kind: 'unknown' },
  ];
  const ended = toolFrame('codex', { kind: 'tool_call_ended', callId: 'f', result: 'ok', content: [], fileChanges: changes });
  assert.deepEqual(ended.fileChanges, changes.map(({ path, kind }) => ({ path, status: kind })));
  const many = Array.from({ length: 40 }, (_, index) => ({ path: `p${index}`, kind: 'added' }));
  const bounded = toolFrame('codex', { kind: 'tool_call_ended', callId: 'f', result: 'ok', fileChanges: many });
  assert.equal(bounded.fileChanges.length, 32);
  assert.deepEqual(bounded.fileChanges.at(-1), { path: 'p31', status: 'added' });
});

test('tool names from multi-line titles become one bounded line', () => {
  const title = `\n cat <<EOF > a.txt\r\n${'x'.repeat(400)}`;
  const started = toolFrame('qwen', { kind: 'tool_call_started', callId: 'c', tool: title });
  assert.equal(started.tool, `cat <<EOF > a.txt ${'x'.repeat(238)}`);
  assert.equal(toolFrame('qwen', { kind: 'tool_call_ended', callId: 'c', result: 'ok' }, started).tool, started.tool);
  assert.equal(toolFrame('qwen', { kind: 'tool_call_started', callId: 'c', tool: ' \u001f\n' }).tool, 'unknown');
  assert.equal(toolFrame('claude', { kind: 'tool_call_started', callId: 'c', tool: 'Bash', input: '{"command":"ls"}' }).tool, 'Bash');
});

test('a native outcome message keeps at most 16 KiB from both ends', () => {
  const outcome = outcomeOf({ kind: 'failed', code: 'boom', reason: `${'a'.repeat(1 << 20)}${'b'.repeat(1 << 20)}` });
  assert.deepEqual(outcome, { kind: 'failed', code: 'boom', message: `${'a'.repeat(8 << 10)}${'b'.repeat(8 << 10)}` });
  assert.deepEqual(outcomeOf({ kind: 'completed' }), { kind: 'completed', code: undefined, message: undefined });
});

test('bounded names neither end in a space nor split a surrogate pair', () => {
  assert.equal(boundedName(`${'a'.repeat(63)} b`, 64), 'a'.repeat(63));
  assert.equal(boundedName(`${'a'.repeat(63)}\u{1f642}`, 64), `${'a'.repeat(63)}\ufffd`);
});

test('tool input replacement keeps an ended call state', () => {
  const started = toolFrame('claude', { kind: 'tool_call_started', callId: 'c', tool: 'Bash' });
  const complete = toolFrame('claude', { kind: 'tool_call_input', callId: 'c', input: '{"command":"ls"}' }, started);
  assert.equal(complete.input, '{"command":"ls"}');
  assert.equal(complete.state, 'started');
  assert.deepEqual({ kind: complete.action.kind, command: complete.action.command }, { kind: 'run_command', command: 'ls' });
  const ended = toolFrame('claude', { kind: 'tool_call_ended', callId: 'c', result: 'ok' }, complete);
  const late = toolFrame('claude', { kind: 'tool_call_input', callId: 'c', input: '{"command":"pwd"}' }, ended);
  assert.equal(late.state, 'ended');
  assert.equal(late.input, '{"command":"pwd"}');
  assert.equal(late.action.command, 'pwd');
});

test('tool frames report native exit status as a signed 32-bit value', () => {
  assert.equal(toolFrame('pi', { kind: 'tool_call_ended', callId: 'c', result: 'failed', exitCode: 0xC0000005 }).exitCode, -1073741819);
  assert.equal(toolFrame('pi', { kind: 'tool_call_ended', callId: 'c', result: 'ok', exitCode: 0 }).exitCode, 0);
  assert.equal('exitCode' in toolFrame('pi', { kind: 'tool_call_ended', callId: 'c', result: 'ok', exitCode: null }), false);
});

test('frame encoding omits null fields while redacting the execution handle', () => {
  const encoded = encodeFrame({ type: 'step', model: 'm', effort: null, nested: { keep: null, ok: 1 }, note: 'secret' }, 'secret');
  assert.deepEqual(JSON.parse(encoded), { type: 'step', model: 'm', nested: { ok: 1 }, note: '[redacted]' });
});

test('non-integer token and context reports stay absent', () => {
  const steps = { metrics: {} };
  const metrics = new Metrics(steps, { contextUsage: () => ({ value: { tokens: 1.5, contextWindow: 10 } }) }, 'pi');
  metrics.event({ kind: 'usage', usage: { tokens: { input: 10, output: 2.5, cacheRead: 0, cacheWrite: 0 } } });
  assert.equal(steps.metrics.usage, undefined);
  assert.equal(steps.metrics.context, undefined);
});

test('reasoning first reported after earlier output stays within the step output', () => {
  const steps = { metrics: {} };
  const metrics = new Metrics(steps, {}, 'codex');
  metrics.event({ kind: 'usage', usage: { tokens: { input: 10, output: 100, cacheRead: 0, cacheWrite: 0 } } });
  assert.deepEqual(steps.metrics.usage, { input: 10, output: 100, cacheRead: 0, cacheWrite: 0 });
  metrics.event({ kind: 'usage', usage: { tokens: { input: 20, output: 102, cacheRead: 0, cacheWrite: 0, reasoning: 90 } } });
  assert.deepEqual(steps.metrics.usage, { input: 10, output: 2, cacheRead: 0, cacheWrite: 0, reasoning: 2 });
});

test('decreasing native token totals report no negative delta', () => {
  const steps = { metrics: {} };
  const metrics = new Metrics(steps, {}, 'pi');
  metrics.event({ kind: 'usage', usage: { tokens: { input: 10, output: 10, cacheRead: 0, cacheWrite: 0 } } });
  metrics.event({ kind: 'usage', usage: { tokens: { input: 20, output: 4, cacheRead: 0, cacheWrite: 0 } } });
  assert.deepEqual(steps.metrics.usage, { input: 10, output: 0, cacheRead: 0, cacheWrite: 0 });
});
