import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const fixture = fileURLToPath(new URL('./dist/fixture.mjs', import.meta.url));

async function run(t, input, nativeSessionId, onFrame) {
  const child = spawn(process.execPath, [fixture], { stdio: ['pipe', 'pipe', 'inherit'] });
  t.after(() => child.kill());
  const exited = new Promise((resolve, reject) => {
    child.once('close', (code, signal) => resolve({ code, signal }));
    child.once('error', reject);
  });
  child.stdin.on('error', err => child.kill() && assert.fail(err.message));
  const send = command => child.stdin.write(`${JSON.stringify(command)}\n`);
  const frames = [];
  const streamEpoch = nativeSessionId ? 'resumed-epoch' : 'first-epoch';
  send({ type: 'start', id: 1, streamEpoch, plan: { turnId: 'fixture-turn', cwd: process.cwd(), input, nativeSessionId } });
  for await (const line of createInterface({ input: child.stdout })) {
    const frame = JSON.parse(line);
    frames.push(frame);
    onFrame?.(frame, send);
  }
  assert.deepEqual(await exited, { code: 0, signal: null });
  const stream = frames.filter(frame => frame.type !== 'result');
  assert.deepEqual(stream.map(frame => frame.seq), stream.map((_, index) => index + 1));
  assert(stream.every(frame => frame.streamEpoch === streamEpoch));
  return frames;
}

const text = frames => frames.find(frame => frame.event?.kind === 'text_delta')?.event.text;

test('a second bridge opens the saved native ID in a fresh stream, then both processes exit', { timeout: 10000 }, async t => {
  const fresh = await run(t, 'hello');
  const sessionId = fresh[0].nativeSessionId;
  assert(sessionId);
  assert.equal(text(fresh), 'fixture:hello:new');
  assert.equal(fresh.at(-1).type, 'turn_ended');
  assert.equal(fresh.at(-1).outcome.kind, 'completed');
  const resumed = await run(t, 'resume', sessionId);
  assert.equal(resumed[0].nativeSessionId, sessionId);
  assert.equal(text(resumed), `fixture:resume:${sessionId}`);
  assert.equal(resumed.at(-1).type, 'turn_ended');
});

test('an abort gets a control acknowledgement and a separate native terminal event', { timeout: 10000 }, async t => {
  const frames = await run(t, 'wait-for-abort', undefined, (frame, send) => {
    if (frame.event?.kind === 'text_delta') send({ type: 'abort', id: 2 });
  });
  assert.equal(frames.find(frame => frame.type === 'result' && frame.id === 2)?.outcome.kind, 'accepted');
  assert.equal(frames.find(frame => frame.type === 'turn_ended')?.outcome.kind, 'aborted');
});

test('OAR observing a runtime exit does not fabricate native turn_ended', { timeout: 10000 }, async t => {
  const frames = await run(t, 'exit-without-end');
  assert.equal(frames.at(-1).type, 'error');
  assert.equal(frames.at(-1).code, 'no_turn_end');
  assert(!frames.some(frame => frame.type === 'turn_ended'));
});
