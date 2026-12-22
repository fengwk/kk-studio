import assert from 'node:assert/strict';

// Shared offline scenario definitions and behavioral assertions for tests and recording.
export function registerScenarios(test, scenario) {
const text = frames => frames.filter(f => f.type === 'text').map(f => f.text).join('');
for (const [name, input] of [['single subagent', 'BEGIN'], ['background shell', 'BEGIN_SHELL'], ['two parallel subagents', 'BEGIN_TWO']]) {
  test(`pi RPC: ${name} wakes the main agent`, { timeout: 30000 }, async () => {
    const frames = await scenario('pi', input);
    assert(frames.some(f => f.type === 'waiting'));
    assert(frames.some(f => f.type === 'resumed'));
    assert(text(frames).includes('FINAL_REPORT'));
    assert.equal(frames.filter(f => f.type === 'job' && f.job.status === 'COMPLETED').length, input === 'BEGIN_TWO' ? 2 : 1);
  });
}
test('pi RPC: waiting steer answers before receiving the job receipt', { timeout: 30000 }, async () => {
  let sent = false;
  const frames = await scenario('pi', 'BEGIN', (frame, send) => {
    if (frame.type === 'waiting' && !sent) { sent = true; send({ type: 'steer', requestId: 'ping', input: 'PING' }); }
  });
  assert(text(frames).includes('PONG'));
  assert(text(frames).includes('FINAL_REPORT'));
  assert(frames.findIndex(f => f.type === 'text' && f.text.includes('PONG')) < frames.findIndex(f => f.type === 'job' && f.job.status === 'COMPLETED'));
  assert.equal(frames.find(f => f.type === 'input')?.requestId, 'ping');
});
test('pi RPC: waiting abort ends all jobs without waking the model', { timeout: 30000 }, async () => {
  const frames = await scenario('pi', 'BEGIN', (frame, send) => { if (frame.type === 'waiting') send({ type: 'abort' }); });
  assert.equal(frames.filter(f => f.type === 'ended')[0].outcome.kind, 'aborted');
  assert(frames.some(f => f.type === 'job' && f.job.status === 'CANCELLED'));
  assert(!text(frames).includes('FINAL_REPORT'));
});
test('pi RPC: 40000 streamed fragments survive without a turn budget', { timeout: 30000 }, async () => {
  const frames = await scenario('pi', 'BEGIN_LONG');
  assert.equal(text(frames), 'x'.repeat(40000));
  assert.equal(frames.at(-1).outcome.kind, 'completed');
});
for (const [name, input] of [['background Bash', 'BEGIN_BG'], ['background subagent', 'BEGIN_AGENT'], ['completion during main step', 'BEGIN_RACE']]) {
  test(`Claude stream-json: ${name}`, { timeout: 30000 }, async () => {
    const frames = await scenario('claude', input);
    assert(text(frames).includes('FINAL_REPORT'));
    assert(frames.some(f => f.type === 'job' && f.job.status === 'COMPLETED'));
    if (!input.includes('RACE')) assert(frames.some(f => f.type === 'waiting'));
  });
}
test('Claude stream-json: steer while waiting', { timeout: 30000 }, async () => {
  let sent = false;
  const frames = await scenario('claude', 'BEGIN_BG', (frame, send) => {
    if (frame.type === 'waiting' && !sent) { sent = true; send({ type: 'steer', requestId: 'ping', input: 'PING' }); }
  });
  assert(text(frames).includes('PONG'));
  assert(text(frames).includes('FINAL_REPORT'));
});
test('Claude stream-json: abort while waiting', { timeout: 30000 }, async () => {
  const frames = await scenario('claude', 'BEGIN_BG', (frame, send) => { if (frame.type === 'waiting') send({ type: 'abort' }); });
  assert.equal(frames.find(f => f.type === 'ended').outcome.kind, 'aborted');
  assert(frames.some(f => f.type === 'job' && f.job.status === 'CANCELLED'));
});
test('Claude stream-json: stop one task while its sibling continues', { timeout: 30000 }, async () => {
  let stopped = false;
  const frames = await scenario('claude', 'BEGIN_TWO', (frame, send) => {
    if (frame.type === 'waiting' && !stopped) { stopped = true; send({ type: 'stop_job', jobId: 'job-1' }); }
  });
  assert(frames.some(f => f.type === 'job' && f.job.jobId === 'job-1' && f.job.status === 'CANCELLED'));
  assert(frames.some(f => f.type === 'job' && f.job.jobId === 'job-2' && f.job.status === 'COMPLETED'));
  assert(text(frames).includes('FINAL_REPORT'));
});

test('native exit during waiting settles jobs before the single failed terminal frame', { timeout: 30000 }, async () => {
  const frames = await scenario('claude', 'BEGIN_EXIT');
  assert.equal(frames.at(-1).outcome.kind, 'failed');
  assert.equal(frames.at(-1).outcome.code, 'runtime_exited');
  assert.equal(frames.at(-2).type, 'job');
  assert.equal(frames.at(-2).job.status, 'UNKNOWN');
});


test('native exit finalizes preview instead of replacing it with UNKNOWN', { timeout: 30000 }, async () => {
  const frames = await scenario('claude', 'BEGIN_EXIT_PREVIEW');
  assert.equal(frames.at(-1).outcome.code, 'runtime_exited');
  assert.equal(frames.at(-2).job.status, 'COMPLETED');
  assert.equal(frames.filter(f => f.type === 'job' && f.job.endedAt).length, 1);
});


for (const type of ['abort', 'stop_job']) {
  test(`${type} finalizes the preview with native status before stopping`, { timeout: 30000 }, async () => {
    let sent = false;
    const frames = await scenario('claude', 'BEGIN_STOP_PREVIEW', (frame, send) => {
      if (frame.type === 'waiting' && !sent) { sent = true; send({ type, jobId: 'job-1' }); }
    });
    assert.equal(frames.find(f => f.type === 'job' && f.job.endedAt).job.status, 'COMPLETED');
    assert.equal(frames.filter(f => f.type === 'job' && f.job.endedAt).length, 1);
  });
}

}
