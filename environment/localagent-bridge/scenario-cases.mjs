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
    if (input === 'BEGIN_TWO') {
      // Pi publishes the surviving job's activity snapshot before sending the first receipt.
      const waiting = frames.findIndex(f => f.type === 'waiting');
      const events = frames.slice(waiting).filter(f => ['waiting', 'job', 'resumed'].includes(f.type));
      assert.deepEqual(events.map(f => f.type === 'job' ? [f.job.jobId, f.job.status] : f.type), [
        'waiting', ['job-2', 'RUNNING'], 'resumed', ['job-1', 'COMPLETED'],
        'waiting', 'resumed', ['job-2', 'COMPLETED'],
      ]);
      assert.deepEqual(events[1].job, frames.slice(0, waiting).findLast(f => f.job?.jobId === 'job-2').job);
    }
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

test('contract: bridge frames cover OAR optional fields and boundaries', { timeout: 30000 }, async () => {
  const frames = await scenario('codex', 'contract', undefined, { entry: 'contract-fixture.mjs' });
  const stream = frames.filter(f => f.type !== 'result');
  const question = stream.find(f => f.type === 'question').question;
  assert.equal(question.questions[0].question, 'Continue\u0000?');
  assert.equal(question.questions[0].header, 'Head\u0000');
  assert.equal(question.questions[0].options[0].label, 'Yes\u0000');
  assert.equal(question.questions[0].options[0].description, 'Desc\u0000');
  assert.equal(stream.find(f => f.type === 'text').text, 'a'.repeat(16380) + '\u0000'.repeat(4));
  assert.equal(stream.find(f => f.type === 'thinking').text, 'think');
  const tools = stream.filter(f => f.type === 'tool');
  const ended = tools.find(f => f.callId.startsWith('sha256:') && f.state === 'ended');
  assert.equal(ended.callId, 'sha256:' + (await import('node:crypto')).createHash('sha256').update(`call_codex_${'x'.repeat(500)}`).digest('hex'));
  assert(Buffer.byteLength(ended.callId) <= 256);
  assert.equal(ended.input, 'b'.repeat(32764) + '\u0000'.repeat(4));
  assert.equal(ended.output.text, 'c'.repeat(16380) + '\u0000'.repeat(4));
  assert.equal(ended.output.bytes, 16384);
  assert.equal(ended.output.images, 1);
  assert.equal(ended.exitCode, -1073741819);
  assert.equal(ended.action.kind, 'edit_file');
  assert.equal(ended.fileChanges.length, 32);
  assert.deepEqual(ended.fileChanges.slice(0, 4), [
    { path: 'added.txt', status: 'added' },
    { path: 'before.txt', status: 'modified' },
    { path: 'deleted.txt', status: 'deleted' },
    { path: 'unknown.txt', status: 'unknown' },
  ]);
  const failed = tools.find(f => f.callId === 'call-fail' && f.state === 'ended');
  assert.equal(failed.result, 'failed');
  assert.equal(failed.exitCode, 1);
  assert.equal(failed.action.kind, 'run_command');
  assert.equal(failed.action.command, 'false');
  const deltaTools = tools.filter(f => f.callId === 'call-delta');
  assert.equal(deltaTools.length, 3);
  assert.deepEqual(deltaTools.map(f => f.state), ['started', 'started', 'ended']);
  assert.equal(deltaTools[0].input, undefined);
  assert.equal(deltaTools[1].input, 'ls');
  assert.equal(deltaTools[1].action.kind, 'run_command');
  assert.equal(deltaTools[1].action.command, 'ls');
  assert.equal(deltaTools.at(-1).input, 'ls');
  assert.equal(deltaTools.at(-1).action.command, 'ls');
  const steps = stream.filter(f => f.type === 'step');
  assert.equal(steps.length, 2);
  assert.equal(steps[0].model, 'contract-model');
  assert.equal(steps[0].effort, 'high');
  assert.deepEqual(steps[0].usage, { input: 85, output: 20, cacheRead: 10, cacheWrite: 5, reasoning: 7 });
  assert.deepEqual(steps[0].context, { tokens: 123, window: 1000 });
  assert.equal(steps[1].model, 'contract-model');
  assert.equal('effort' in steps[1], false);
  const jobs = stream.filter(f => f.type === 'job').map(f => f.job);
  const task = jobs.filter(j => j.jobId === 'agent-task').at(-1);
  assert.equal([...task.title].length, 200);
  assert.equal(task.title, `${'T'.repeat(195)}${'🙂'.repeat(5)}`);
  assert.equal([...task.activity].length, 200);
  assert.equal(task.activity, `${'A'.repeat(195)}${'🙂'.repeat(5)}`);
  assert.equal(task.callId, ended.callId);
  assert.equal(task.report, `${'r'.repeat(16380)}${'\u0000'.repeat(4)}`);
  assert.equal(task.error, 'task\u0000error');
  assert.equal(task.status, 'FAILED');
  const native = jobs.filter(j => j.jobId === 'native-job').at(-1);
  assert.equal(native.turns, 4);
  assert.equal(native.toolCalls, 6);
  assert.equal(native.model, 'child-model');
  assert.equal(native.callId, ended.callId);
  assert.equal(native.status, 'COMPLETED');
  assert.equal(native.stoppable, false);
  assert.equal(native.report, `${'r'.repeat(16380)}${'\u0000'.repeat(4)}`);
  assert(stream.some(f => f.type === 'compaction' && f.trigger === 'auto' && !Object.hasOwn(f, 'preTokens')));
  assert.equal(stream.at(-1).type, 'ended');
  assert.equal(stream.at(-1).outcome.kind, 'completed');
  assert.equal(stream.at(-1).outcome.code, 'done');
  assert.equal(stream.at(-1).outcome.message, 'finished');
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
  assert.equal(frames.filter(f => f.type === 'job' && !['RUNNING', 'STOPPING'].includes(f.job.status)).length, 1);
});


for (const type of ['abort', 'stop_job']) {
  test(`${type} finalizes the preview with native status before stopping`, { timeout: 30000 }, async () => {
    let sent = false;
    const frames = await scenario('claude', 'BEGIN_STOP_PREVIEW', (frame, send) => {
      if (frame.type === 'waiting' && !sent) { sent = true; send({ type, jobId: 'job-1' }); }
    });
    const settled = frames.filter(f => f.type === 'job' && !['RUNNING', 'STOPPING'].includes(f.job.status));
    assert.equal(settled[0].job.status, 'COMPLETED');
    assert.equal(settled.length, 1);
  });
}

}
