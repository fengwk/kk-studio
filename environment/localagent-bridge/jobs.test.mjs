import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Jobs } from './jobs.mjs';
test('task facts and pi structured receipts update complete job snapshots without reading text', () => {
  const frames = [], receipts = [];
  const jobs = new Jobs((_, frame) => frames.push(frame.job), { stoppable: true, onReceipt: id => receipts.push(id) });
  jobs.event({ kind: 'task_started', taskId: 'a', taskType: 'agent', background: true, description: 'First' });
  jobs.event({ kind: 'task_updated', taskId: 'a', description: 'Reading' });
  assert.equal(jobs.jobs.get('a').activity, 'Reading');
  jobs.event({ kind: 'task_ended', taskId: 'a', status: 'stopped' });
  assert.deepEqual(receipts, []);
  jobs.native({ type: 'tool_execution_end', toolCallId: 'call', result: { details: { job: { id: 'pi', kind: 'subagent', summary: 'Second' } } } });
  assert.equal(jobs.jobs.get('pi').stoppable, false);
  jobs.snapshot({ method: 'setStatus', statusKey: 'pi-base:jobs', statusText: JSON.stringify({ v: 1, jobs: [{ id: 'pi', kind: 'subagent', status: 'running', turns: 4, toolCalls: 5, activity: 'Test', model: 'm' }] }) });
  assert.equal(jobs.jobs.get('pi').turns, 4);
  jobs.native({ type: 'message_end', message: { role: 'custom', customType: 'pi-base-job-result', details: { jobs: [{ id: 'pi', outcome: 'completed', report: 'OK' }] } } });
  assert.deepEqual(receipts, ['pi']);
  jobs.native({ type: 'message_end', message: { content: 'job id=guessed completed' } });
  assert.equal(jobs.jobs.size, 2);
  assert.equal(jobs.live.length, 0);
  assert.equal(frames.at(-1).report, 'OK');
});
test('endedJobIds are cancellation facts and malformed activity snapshots diagnose once atomically', () => {
  const receipts = [], diagnostics = [];
  const jobs = new Jobs(() => {}, { onReceipt: id => receipts.push(id) });
  jobs.native({ type: 'tool_execution_end', result: { details: { job: { id: 'a', kind: 'shell' } } } });
  jobs.native({ type: 'tool_execution_end', result: { details: { endedJobIds: ['a'], outcomes: { a: 'cancelled' } } } });
  assert.deepEqual(receipts, []);
  for (const statusText of ['{', 'x'.repeat(8193), JSON.stringify({ v: 1, jobs: [{ id: 'bad', kind: 'shell', status: 'running', turns: -1 }] })]) jobs.snapshot({ method: 'setStatus', statusKey: 'pi-base:jobs', statusText }, line => diagnostics.push(line));
  assert.equal(diagnostics.length, 1);
  assert.equal(jobs.jobs.has('bad'), false);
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
  assert.equal(jobs.live[0].endedAt, undefined);
  assert.equal(jobs.live[0].stoppable, true);
});
