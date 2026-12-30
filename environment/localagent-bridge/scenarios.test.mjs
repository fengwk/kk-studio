import assert from 'node:assert/strict';
import { test } from 'node:test';
import { scenario } from './scenario-support.mjs';
import { registerScenarios } from './scenario-cases.mjs';
registerScenarios(test, scenario);

test('a refused native task stop does not fabricate cancellation or end the session', { timeout: 10000 }, async () => {
  const frames = await scenario('claude', 'BEGIN_AGENT', (frame, send) => {
    if (frame.type === 'waiting') send({ type: 'abort' });
    if (frame.type === 'result' && frame.id === 2 && frame.outcome.kind === 'unknown') {
      send({ type: 'steer', requestId: 'ping', input: 'PING' });
    }
  }, { env: { KK_FIXTURE_STOP_REFUSED: '1' } });
  assert.deepEqual(frames.find(f => f.type === 'result' && f.id === 2)?.outcome, { kind: 'unknown', code: 'operation_failed' });
  assert.deepEqual(frames.filter(f => f.type === 'job' && f.job.status !== 'RUNNING').map(f => f.job.status), ['COMPLETED']);
  assert.equal(frames.find(f => f.type === 'ended')?.outcome.kind, 'completed');
});
