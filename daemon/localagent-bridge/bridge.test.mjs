import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { createInterface } from 'node:readline';
import { Writable } from 'node:stream';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { frameWriter } from './output.mjs';

const fixture = fileURLToPath(new URL('./dist/fixture.mjs', import.meta.url));

async function run(t, input, nativeSessionId, onFrame, freshSessionInput) {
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
  send({ type: 'start', id: 1, streamEpoch, plan: { turnId: 'fixture-turn', cwd: process.cwd(), input, nativeSessionId, freshSessionInput } });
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

test('assistant text is split losslessly and tool output is a bounded secret-free preview', { timeout: 10000 }, async t => {
  const frames = await run(t, 'projection');
  const events = frames.filter(frame => frame.type === 'event').map(frame => frame.event);
  assert.equal(events.filter(event => event.kind === 'text_delta').map(event => event.text).join(''), 'A🙂漢'.repeat(7000));
  assert.equal(events.filter(event => event.kind === 'reasoning').map(event => event.content.text).join(''), 'R'.repeat(40 * 1024));
  const started = events.find(event => event.kind === 'tool_call_started');
  assert(started);
  assert(Buffer.byteLength(started.input) <= 1024);
  const ended = events.find(event => event.kind === 'tool_call_ended');
  assert(ended);
  assert.equal(ended.result, 'ok');
  assert(Buffer.byteLength(ended.content.text) <= 4096);
  assert(ended.content.text.includes('[image omitted]'));
  assert.equal(ended.content.images, 1);
  assert.equal(ended.content.other, 1);
  assert.equal(ended.content.truncated, true);
  assert(!JSON.stringify(frames).includes('BASE64_SECRET_MARKER'));
  assert(!JSON.stringify(frames).includes('OTHER_SECRET_MARKER'));
  assert.equal(frames.at(-1).type, 'turn_ended');
  assert.equal(frames.at(-1).outcome.kind, 'completed');
  assert(frames.every(frame => Buffer.byteLength(JSON.stringify(frame)) < 128 * 1024));
  assert(events.findIndex(event => event.kind === 'text_delta')
    < events.findIndex(event => event.kind === 'reasoning'));
  assert(events.findIndex(event => event.kind === 'reasoning')
    < events.findIndex(event => event.kind === 'tool_call_started'));
  assert(events.findIndex(event => event.kind === 'tool_call_started')
    < events.findIndex(event => event.kind === 'tool_call_ended'));
});

test('an abort gets a control acknowledgement and a separate native terminal event', { timeout: 10000 }, async t => {
  const frames = await run(t, 'wait-for-abort', undefined, (frame, send) => {
    if (frame.event?.kind === 'text_delta') send({ type: 'abort', id: 2 });
  });
  assert.equal(frames.find(frame => frame.type === 'result' && frame.id === 2)?.outcome.kind, 'accepted');
  assert.equal(frames.find(frame => frame.type === 'turn_ended')?.outcome.kind, 'aborted');
});

test('an unexpected resume ID falls back without sending the resume input', { timeout: 10000 }, async t => {
  const frames = await run(t, 'resume', 'wrong-session-id', undefined, 'handoff');
  assert.equal(text(frames), 'fixture:handoff:new');
  assert.equal(frames.filter(frame => frame.type === 'session').length, 1);
  assert.equal(frames.at(-1).type, 'turn_ended');
});

test('a native exit after prompt does not fall back or fabricate native turn_ended', { timeout: 10000 }, async t => {
  const frames = await run(t, 'exit-without-end', 'saved-session', undefined, 'handoff');
  assert.equal(text(frames), 'fixture:exit-without-end:saved-session');
  assert.equal(frames.filter(frame => frame.type === 'session').length, 1);
  assert.equal(frames.at(-1).type, 'error');
  assert.equal(frames.at(-1).code, 'no_turn_end');
  assert(!frames.some(frame => frame.type === 'turn_ended'));
});

test('reusing the start ID stops the session without dispatching the duplicate', { timeout: 10000 }, async t => {
  const frames = await run(t, 'wait-for-abort', undefined, (frame, send) => {
    if (frame.event?.kind === 'text_delta') send({ type: 'abort', id: 1 });
  });
  assert.equal(frames.at(-1).type, 'error');
  assert.equal(frames.at(-1).code, 'duplicate_command_id');
  assert.equal(frames.filter(frame => frame.type === 'result' && frame.id === 1).length, 1);
  assert(!frames.some(frame => frame.type === 'turn_ended'));
});

test('stdout pauses until drain, flushes FIFO, and closes on buffer overflow', { timeout: 10000 }, async () => {
  const writes = [];
  const releases = [];
  const stdout = new Writable({ highWaterMark: 1, write(chunk, _, release) {
    writes.push(chunk.toString());
    releases.push(release);
  } });
  const failures = [];
  const output = frameWriter(stdout, error => failures.push(error.message), 32);
  const frames = ['event\n', 'turn_ended\n', 'result\n'];
  for (const frame of frames) output.write(frame);
  assert.deepEqual(writes, frames.slice(0, 1));
  let flushed = false;
  const flushing = output.flush().then(() => { flushed = true; });
  for (let sent = 1; sent <= frames.length; sent++) {
    assert.equal(flushed, false);
    assert.deepEqual(writes, frames.slice(0, sent));
    const drained = once(stdout, 'drain');
    releases.shift()();
    await drained;
  }
  await flushing;
  assert.equal(flushed, true);
  assert.deepEqual(failures, []);

  output.write('a'.repeat(16));
  output.write('b'.repeat(16));
  const closed = once(stdout, 'close');
  output.write('c');
  assert.deepEqual(failures, ['bridge stdout buffer limit exceeded']);
  releases.shift()();
  await closed;
  assert.deepEqual(writes, [...frames, 'a'.repeat(16)]);
});

test('a burst beyond the buffer limit exits even if the real stdout pipe is unread', { timeout: 10000 }, async t => {
  const child = spawn(process.execPath, [fixture], { stdio: ['pipe', 'pipe', 'pipe'] });
  t.after(() => { child.kill(); child.stdout.destroy(); });
  const exited = once(child, 'exit');
  let diagnostic = '';
  child.stderr.setEncoding('utf8').on('data', chunk => { diagnostic += chunk; });
  const diagnosticsRead = once(child.stderr, 'end');
  child.stdin.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'burst-epoch', plan: { cwd: process.cwd(), input: 'burst' } })}\n`);
  assert.deepEqual(await exited, [1, null]);
  await diagnosticsRead;
  assert.match(diagnostic, /bridge stdout buffer limit exceeded/);
});
