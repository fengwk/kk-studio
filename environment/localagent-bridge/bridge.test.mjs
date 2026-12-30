import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { once } from 'node:events';
import { chmod, copyFile, mkdtemp, readFile, realpath, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { delimiter, dirname, join } from 'node:path';
import { createInterface } from 'node:readline';
import { Writable } from 'node:stream';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { assertOrder } from './test-order.mjs';
import { frameWriter } from './output.mjs';
import { inventory } from './inventory.mjs';
import { listModels, open, probe, runtimes } from './runtime.mjs';
import { atLeast, parseVersion } from './version.mjs';

const fixture = fileURLToPath(new URL('./dist/fixture.mjs', import.meta.url));
const main = fileURLToPath(new URL('./main.mjs', import.meta.url));
const execute = promisify(execFile);

async function fakeCLI(t, command) {
  const directory = await mkdtemp(join(tmpdir(), 'kk-bridge-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const cwd = await realpath(directory);
  const script = join(cwd, command);
  await copyFile(new URL('./fake-claude.mjs', import.meta.url), script);
  let executable = script;
  if (process.platform === 'win32') {
    executable += '.cmd';
    await writeFile(executable, `@"${process.execPath}" "${script}" %*\r\n`);
  } else {
    await chmod(executable, 0o700);
  }
  return { cwd, env: {
    PATH: [cwd, dirname(process.execPath)].join(delimiter),
    HOME: cwd, USERPROFILE: cwd, TMPDIR: cwd, TEMP: cwd,
    OAR_CLAUDE_BIN: executable, KK_IPC_ADDR: '127.0.0.1:1', KK_EXECUTION_HANDLE: 'fixture-handle',
  } };
}

async function run(t, input, options = {}) {
  const { nativeSessionId, onFrame, freshSessionPrefix, env, cwd = process.cwd(), runtime, type = 'start', diagnostics, appendSystemPrompt } = options;
  const child = spawn(process.execPath, [fixture], { cwd, env, stdio: ['pipe', 'pipe', diagnostics ? 'pipe' : 'inherit'] });
  if (diagnostics) child.stderr.setEncoding('utf8').on('data', diagnostics);
  t.after(() => child.kill());
  const exited = new Promise((resolve, reject) => {
    child.once('close', (code, signal) => resolve({ code, signal }));
    child.once('error', reject);
  });
  child.stdin.on('error', err => child.kill() && assert.fail(err.message));
  const send = command => child.stdin.write(`${JSON.stringify(command)}\n`);
  const frames = [];
  const streamEpoch = nativeSessionId ? 'resumed-epoch' : 'first-epoch';
  send({ type, id: 1, streamEpoch, plan: { runId: '9007199254740993', cwd, input, nativeSessionId, freshSessionPrefix,
    runtime, appendSystemPrompt, nativeAgent: runtime === 'claude' ? 'fixture-profile' : undefined } });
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

const text = frames => frames.filter(frame => frame.type === 'text').map(frame => frame.text).join('');

test('the list-models CLI emits a definite unsupported result for an unknown runtime', async () => {
  const { stdout } = await execute(process.execPath, [main, '--list-models', 'missing', process.cwd()]);
  assert.deepEqual(JSON.parse(stdout), { kind: 'UNSUPPORTED', detail: 'unknown LocalAgent runtime' });
});

test('listModels bounds runtime listing and maps OAR model results', async () => {
  const cwd = process.cwd();
  const calls = [];
  const runtime = {
    installation: async options => { calls.push(['installation', options]); return { kind: 'available', version: '1.0.0' }; },
    listModels: async (installation, options) => {
      calls.push(['listModels', installation, options]);
      return { kind: 'ok', models: [{ id: 'm1', displayName: 'Model One', provider: { id: 'provider', displayName: 'Provider' },
        effortLevels: ['low', 'high'], defaultEffort: 'high', default: true, disabled: { reason: 'unavailable' } }] };
    },
  };
  const registry = new Map([['stub', { runtime }]]);
  assert.deepEqual(await listModels('stub', cwd, registry), { kind: 'OK', models: [{ id: 'm1', displayName: 'Model One',
    providerId: 'provider', providerName: 'Provider', effortLevels: ['low', 'high'], defaultEffort: 'high', isDefault: true,
    disabledReason: 'unavailable' }] });
  assert.deepEqual(calls[1], ['listModels', { kind: 'available', version: '1.0.0' }, { cwd, timeoutMs: 8000 }]);

  runtime.listModels = async () => ({ kind: 'unauthenticated', detail: 'sign in' });
  assert.deepEqual(await listModels('stub', cwd, registry), { kind: 'UNAUTHENTICATED', detail: 'sign in' });
  runtime.listModels = async () => ({ kind: 'unsupported', reason: 'version too old' });
  assert.deepEqual(await listModels('stub', cwd, registry), { kind: 'UNSUPPORTED', detail: 'version too old' });
  assert.equal((await listModels('missing', cwd, registry)).kind, 'UNSUPPORTED');
  assert.equal((await listModels('stub', 'relative', registry)).kind, 'UNSUPPORTED');
  runtime.installation = async () => ({ kind: 'not_found' });
  assert.deepEqual(await listModels('stub', cwd, registry), { kind: 'UNSUPPORTED', detail: 'CLI installation is not_found' });
});

test('the inventory CLI emits a definite unsupported result for an unknown runtime', async () => {
  const { stdout } = await execute(process.execPath, [main, '--inventory', 'missing', process.cwd(), 'skills']);
  assert.deepEqual(JSON.parse(stdout), { status: 'unsupported', partial: false, items: [] });
});

test('inventory reads native catalogs with explicit cwd and projects only safe labels', async () => {
  const cwd = process.cwd();
  const calls = [];
  const runtime = {
    installation: async options => { calls.push(['installation', options]); return { kind: 'available', version: '1.0.0' }; },
    skills: async (installation, options) => {
      calls.push(['skills', installation, options]);
      return { kind: 'ok', partial: true, items: [
        { name: ' skill ', description: 'line\nbreak', path: '/secret/path', source: 'user', enabled: true },
        { name: 'other' },
        { name: 'bad\u0000', description: 'x'.repeat(600), config: { token: 'secret' } },
      ] };
    },
    commands: async () => ({ kind: 'ok', partial: false, items: [{ name: 'compact', description: 'Compact', aliases: ['c'], argumentHint: '--x' }] }),
    tools: async () => ({ kind: 'ok', partial: false, items: [{ name: 'Read', description: 'Read file', inputSchema: { secret: true } }] }),
    mcpServers: async () => ({ kind: 'ok', partial: false, items: [{ id: 'srv-id', name: 'Server', status: 'connected', error: 'token', env: { TOKEN: 'secret' } }] }),
    listModels: async (installation, options) => {
      calls.push(['listModels', installation, options]);
      return { kind: 'ok', models: [{ id: 'm1', displayName: 'Model One', provider: { id: 'provider', displayName: 'Provider' } }] };
    },
  };
  const registry = new Map([['stub', { runtime }]]);
  const skills = await inventory('stub', cwd, 'skills', registry);
  assert.equal(calls[1][0], 'skills');
  assert.deepEqual(calls[1][2], { cwd, timeoutMs: 8000 });
  assert.equal(skills.status, 'ok');
  assert.equal(skills.partial, true);
  assert.equal(skills.items[0].name, 'skill');
  assert.equal(skills.items[0].description, 'line break');
  assert.deepEqual(Object.keys(skills.items[0]).sort(), ['description', 'name']);
  assert.equal(skills.items[1].name, 'other');
  assert.equal('description' in skills.items[1], false);
  assert.equal(skills.items[2].name, 'bad');
  assert.equal(skills.items[2].description.length, 512);
  assert(!JSON.stringify(skills).includes('secret'));
  assert(!JSON.stringify(skills).includes('/secret/path'));

  assert.deepEqual(await inventory('stub', cwd, 'commands', registry), { status: 'ok', partial: false, items: [{ name: 'compact', description: 'Compact' }] });
  assert.deepEqual(await inventory('stub', cwd, 'tools', registry), { status: 'ok', partial: false, items: [{ name: 'Read', description: 'Read file' }] });
  assert.deepEqual(await inventory('stub', cwd, 'mcpServers', registry), { status: 'ok', partial: false, items: [{ name: 'Server' }] });
  assert.deepEqual(await inventory('stub', cwd, 'models', registry), { status: 'ok', partial: false, items: [{ name: 'Model One', description: 'Provider' }] });

  runtime.skills = async () => ({ kind: 'unsupported', reason: 'no' });
  assert.deepEqual(await inventory('stub', cwd, 'skills', registry), { status: 'unsupported', partial: false, items: [] });
  runtime.skills = async () => ({ kind: 'unavailable', code: 'timeout', reason: 'late' });
  assert.deepEqual(await inventory('stub', cwd, 'skills', registry), { status: 'unavailable', partial: false, items: [] });
  runtime.listModels = async () => ({ kind: 'unauthenticated', detail: 'sign in' });
  assert.deepEqual(await inventory('stub', cwd, 'models', registry), { status: 'unavailable', partial: false, items: [] });
  runtime.listModels = async () => ({ kind: 'unsupported', reason: 'old' });
  assert.deepEqual(await inventory('stub', cwd, 'models', registry), { status: 'unsupported', partial: false, items: [] });
  assert.deepEqual(await inventory('missing', cwd, 'skills', registry), { status: 'unsupported', partial: false, items: [] });
  assert.deepEqual(await inventory('stub', 'relative', 'skills', registry), { status: 'unsupported', partial: false, items: [] });
  assert.deepEqual(await inventory('stub', cwd, 'unknown', registry), { status: 'unsupported', partial: false, items: [] });
  runtime.installation = async () => ({ kind: 'not_found' });
  assert.deepEqual(await inventory('stub', cwd, 'skills', registry), { status: 'unsupported', partial: false, items: [] });
});

test('inventory trims a label cut at a word separator and keeps the batch', async () => {
  const runtime = {
    installation: async () => ({ kind: 'available', version: '1.0.0' }),
    tools: async () => ({ kind: 'ok', items: [{ name: 'tool', description: `${'x'.repeat(511)} next` }, { name: 'other' }] }),
  };
  assert.deepEqual(await inventory('stub', process.cwd(), 'tools', new Map([['stub', { runtime }]])), {
    status: 'ok', partial: true, items: [{ name: 'tool', description: 'x'.repeat(511) }, { name: 'other' }],
  });
});

test('inventory bounds item count, marks partial results and rejects missing readers', async () => {
  const runtime = {
    installation: async () => ({ kind: 'available', version: '1.0.0' }),
    tools: async () => ({ kind: 'ok', partial: false, items: Array.from({ length: 300 }, (_, index) => ({ name: `tool-${index}` })) }),
  };
  const registry = new Map([['stub', { runtime }]]);
  const result = await inventory('stub', process.cwd(), 'tools', registry);
  assert.equal(result.items.length, 256);
  assert.equal(result.items[255].name, 'tool-255');
  assert.equal(result.partial, true);
  const missing = { installation: async () => ({ kind: 'available', version: '1.0.0' }) };
  assert.deepEqual(await inventory('stub', process.cwd(), 'skills', new Map([['stub', { runtime: missing }]])), { status: 'unsupported', partial: false, items: [] });
});

test('a second bridge opens the saved native ID in a fresh stream, then both processes exit', { timeout: 10000 }, async t => {
  const fresh = await run(t, 'hello');
  const sessionId = fresh[0].nativeSessionId;
  assert(sessionId);
  assert.equal(text(fresh), 'fixture:hello:new');
  assert.equal(fresh.at(-1).type, 'ended');
  assert.equal(fresh.at(-1).outcome.kind, 'completed');
  const resumed = await run(t, 'resume', { nativeSessionId: sessionId });
  assert.equal(resumed[0].nativeSessionId, sessionId);
  assert.equal(text(resumed), `fixture:resume:${sessionId}`);
  assert.equal(resumed.at(-1).type, 'ended');
});

test('assistant text is split losslessly and tool output is a bounded secret-free preview', { timeout: 10000 }, async t => {
  const frames = await run(t, 'projection');
  assert.equal(text(frames), 'A🙂漢'.repeat(7000));
  assert.equal(frames.filter(f => f.type === 'thinking').map(f => f.text).join(''), 'R'.repeat(40 * 1024));
  const started = frames.find(f => f.type === 'tool' && f.state === 'started');
  const ended = frames.find(f => f.type === 'tool' && f.state === 'ended');
  assert(started && ended);
  assert(Buffer.byteLength(started.input) <= 32768);
  assert.equal(ended.result, 'ok');
  assert(Buffer.byteLength(ended.output.text) <= 16384);
  assert.equal(ended.output.images, 1);
  assert.equal(ended.output.truncated, true);
  assert(!JSON.stringify(frames).includes('BASE64_SECRET_MARKER'));
  assert(!JSON.stringify(frames).includes('OTHER_SECRET_MARKER'));
  assert.equal(frames.at(-1).type, 'ended');
  assert.equal(frames.at(-1).outcome.kind, 'completed');
  assert(frames.every(f => Buffer.byteLength(JSON.stringify(f)) < 128 * 1024));
  assertOrder(frames);
});

test('an abort gets a control acknowledgement and a separate native terminal event', { timeout: 10000 }, async t => {
  const frames = await run(t, 'wait-for-abort', { onFrame(frame, send) {
    if (frame.type === 'text') send({ type: 'abort', id: 2 });
  } });
  assert.equal(frames.find(frame => frame.type === 'result' && frame.id === 2)?.outcome.kind, 'accepted');
  assert.equal(frames.find(frame => frame.type === 'ended')?.outcome.kind, 'aborted');
});

test('a thrown control after acceptance yields an unknown receipt without ending the turn', { timeout: 10000 }, async t => {
  // Lose the steer receipt after the runtime accepted it, then end the turn separately.
  const frames = await run(t, 'lost-steer-receipt', { onFrame(frame, send) {
    if (frame.type === 'text') send({ type: 'steer', id: 2, requestId: 'follow-up', input: 'follow-up' });
    if (frame.type === 'result' && frame.id === 2) send({ type: 'abort', id: 3 });
  } });
  assert.deepEqual(frames.find(frame => frame.type === 'result' && frame.id === 2)?.outcome,
    { kind: 'unknown', code: 'operation_failed' });
  assert.equal(frames.find(frame => frame.type === 'result' && frame.id === 3)?.outcome.kind, 'accepted');
  assert.equal(frames.find(frame => frame.type === 'ended')?.outcome.kind, 'aborted');
});

test('a native program that cannot open a session reports its own failure first', { timeout: 20000 }, async t => {
  const cwd = await mkdtemp(join(tmpdir(), 'bridge-open-'));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  let diagnostics = '';
  const frames = await run(t, 'hello', { cwd, runtime: 'claude', diagnostics: chunk => { diagnostics += chunk; },
    env: { PATH: dirname(process.execPath), HOME: cwd, TMPDIR: cwd, OAR_CLAUDE_BIN: join(cwd, 'missing-claude'),
      KK_IPC_ADDR: '127.0.0.1:1', KK_EXECUTION_HANDLE: 'fixture-handle' } });
  assert.deepEqual(frames.map(frame => frame.type), ['ended']);
  assert.equal(frames[0].outcome.kind, 'failed');
  assert.equal(frames[0].outcome.code, 'session_open_failed');
  assert.match(diagnostics, /native session did not open: /);
});

test('an unexpected resume ID falls back without sending the resume input', { timeout: 10000 }, async t => {
  const frames = await run(t, 'resume', { nativeSessionId: 'wrong-session-id', freshSessionPrefix: 'handoff' });
  assert.equal(text(frames), 'fixture:handoff\n\nresume:new');
  assert.equal(frames.filter(frame => frame.type === 'session').length, 1);
  assert.equal(frames.at(-1).type, 'ended');
});

test('a native exit after prompt does not fall back or fabricate native turn_ended', { timeout: 10000 }, async t => {
  const frames = await run(t, 'exit-without-end', { nativeSessionId: 'saved-session', freshSessionPrefix: 'handoff' });
  assert.equal(text(frames), 'fixture:exit-without-end:saved-session');
  assert.equal(frames.filter(frame => frame.type === 'session').length, 1);
  assert.equal(frames.at(-1).type, 'ended');
  assert.equal(frames.at(-1).outcome.kind, 'failed');
  assert.equal(frames.filter(frame => frame.type === 'ended').length, 1);
});

test('reusing the start ID stops the session without dispatching the duplicate', { timeout: 10000 }, async t => {
  const frames = await run(t, 'wait-for-abort', { onFrame(frame, send) {
    if (frame.type === 'text') send({ type: 'abort', id: 1 });
  } });
  assert.equal(frames.at(-1).type, 'ended');
  assert.equal(frames.at(-1).outcome.code, 'duplicate_command_id');
  assert.equal(frames.filter(frame => frame.type === 'result' && frame.id === 1).length, 1);
  assert.equal(frames.filter(frame => frame.type === 'ended').length, 1);
});

test('a long native execution streams all steps beyond the former record budget', { timeout: 20000 }, async t => {
  // Exercise real bridge assembly and OAR retention with a fake native process.
  const cli = await fakeCLI(t, 'claude');
  let diagnostic = '';
  const frames = await run(t, 'fixture pressure', {
    ...cli, nativeSessionId: 'saved-session', runtime: 'claude', diagnostics: chunk => { diagnostic += chunk; },
  });
  const reasoning = frames.filter(f => f.type === 'thinking').map(f => f.text);
  assert.equal(reasoning.length, 72);
  assert.deepEqual(reasoning, Array.from({ length: 72 }, (_, index) => `${index}:` + 'R'.repeat(1024)));
  assert.equal(text(frames), Array.from({ length: 72 }, (_, index) => `${index}:` + 'Z'.repeat(256 * 1024)).join(''));
  const retained = JSON.parse(diagnostic);
  assert.equal(retained.clippedText, true);
  assert.equal(retained.clippedTool, true);
  assert(retained.retainedNativeBytes <= (1 << 20), diagnostic);
  assert.equal(frames.filter(f => f.type === 'ended').length, 1);
  assert.equal(frames.at(-1).outcome.kind, 'completed');
  assertOrder(frames);
  // Wait for bridge close and independently verify that its fake CLI is gone.
  const pid = Number(await readFile(join(cli.cwd, 'fixture-pressure-pid'), 'utf8'));
  assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' });
});

test('failed native manual compaction does not report a history compaction', { timeout: 10000 }, async t => {
  const cli = await fakeCLI(t, 'claude');
  const frames = await run(t, undefined, {
    ...cli, env: { ...cli.env, KK_FIXTURE_COMPACT_FAIL: '1' }, nativeSessionId: 'saved-session', runtime: 'claude', type: 'compact',
  });
  assert.deepEqual(frames.map(f => f.type), ['session', 'ended']);
  assert.equal(frames.at(-1).outcome.kind, 'failed');
});

test('probe and native open agree on questions at and above the stable floor', { timeout: 20000 }, async t => {
  // Only OAR's executable override can find this fixture. The old bare-name
  // probe missed it even when native open could launch it.
  const cli = await fakeCLI(t, 'pinned-claude');
  for (const [version, answer] of [['2.1.274-rc.1', false], ['2.1.274+local.1', true], ['2.1.275-rc.1+local', true]]) {
    const env = { ...cli.env, KK_FIXTURE_VERSION: `${version} (Claude Code)` };
    const { stdout } = await execute(process.execPath, [main, '--probe', 'claude'], { env, cwd: cli.cwd });
    const probe = JSON.parse(stdout);
    assert.equal(probe.installed, true, version);
    assert.equal(probe.version, env.KK_FIXTURE_VERSION, version);
    assert.equal(probe.supported, true, version);
    assert.equal(probe.capabilities.answer, answer, version);
    const frames = await run(t, undefined,
      { ...cli, env, nativeSessionId: 'saved-session', runtime: 'claude', type: 'compact' });
    assert.equal(frames[0].capabilities.answer, answer, version);
    assert.equal(frames.at(-1).type, 'ended');
  }
});

test('probe applies version floors within the OpenCode major and requires a stable Pi release', { timeout: 10000 }, async t => {
  const openCode = await fakeCLI(t, 'opencode');
  const pi = await fakeCLI(t, 'pi');
  for (const [cli, runtime, version, supported, steer] of [
    [openCode, 'opencode', 'opencode v2.0.27-rc.1', false, 'unsupported'],
    [openCode, 'opencode', 'opencode v2.2.7-rc.1', true, 'unsupported'],
    [openCode, 'opencode', 'opencode v2.2.8-rc.1', true, 'handshake'],
    [openCode, 'opencode', 'opencode v3.0.0', false, 'unsupported'],
    [pi, 'pi', '1.20.0-rc.1', false, 'unsupported'],
  ]) {
    const { stdout } = await execute(process.execPath, [main, '--probe', runtime],
      { cwd: cli.cwd, env: { ...cli.env, KK_FIXTURE_VERSION: version } });
    const probe = JSON.parse(stdout);
    assert.equal(probe.installed, true, version);
    assert.equal(probe.version, supported ? version : version.split(' v').at(-1), version);
    assert.equal(probe.supported, supported, version);
    assert.equal(probe.capabilities.steer, steer, version);
  }
});

test('SemVer orders numeric and alphanumeric prerelease identifiers and ignores build metadata', () => {
  // Include comparisons that cannot be implemented by dropping the suffix.
  const order = ['1.0.0-alpha', '1.0.0-alpha.1', '1.0.0-alpha.beta', '1.0.0-beta.2', '1.0.0-beta.11', '1.0.0'];
  for (let index = 1; index < order.length; index++) {
    assert(atLeast(parseVersion(order[index]), order[index - 1]));
    assert(!atLeast(parseVersion(order[index - 1]), order[index]));
  }
  assert(atLeast(parseVersion('vendor v1.0.0+local.001'), '1.0.0'));
  assert(atLeast(parseVersion('1.9007199254740993.0'), '1.9007199254740992.1'));
  for (const invalid of ['1.01.0', '1.0.0-01', '1.0.0+', '1.0.0+bad..build', '1.0.0-rc_1']) {
    assert.equal(parseVersion(invalid), undefined, invalid);
  }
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

test('stdout preserves 100000 fragments and 2000 tool frames below the byte budget', { timeout: 10000 }, async () => {
  const received = [];
  let releaseFirst;
  const stdout = new Writable({ highWaterMark: 1, write(chunk, _, release) {
    received.push(chunk.toString());
    if (received.length === 1) releaseFirst = release;
    else release();
  } });
  const failures = [];
  const output = frameWriter(stdout, error => failures.push(error.message));
  const expected = [];
  for (let index = 0; index < 100000; index++) {
    expected.push(`text:${index}\n`);
    if (index % 50 === 0) expected.push(`tool:${index / 50}\n`);
  }
  for (const frame of expected) output.write(frame);
  const flushing = output.flush();
  releaseFirst();
  await flushing;
  assert.deepEqual(failures, []);
  assert.deepEqual(received, expected);
  stdout.destroy();
});

test('a burst beyond the buffer limit exits even if the real stdout pipe is unread', { timeout: 10000 }, async t => {
  const child = spawn(process.execPath, [fixture], { stdio: ['pipe', 'pipe', 'pipe'] });
  t.after(() => { child.kill(); child.stdout.destroy(); });
  const exited = once(child, 'exit');
  let diagnostic = '';
  child.stderr.setEncoding('utf8').on('data', chunk => { diagnostic += chunk; });
  const diagnosticsRead = once(child.stderr, 'end');
  child.stdin.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'burst-epoch', plan: { runId: '9007199254740993', cwd: process.cwd(), input: 'burst' } })}\n`);
  assert.deepEqual(await exited, [1, null]);
  await diagnosticsRead;
  assert.match(diagnostic, /bridge stdout buffer limit exceeded/);
});

const runtimeVersions = {
  claude: '2.1.330 (Claude Code)',
  codex: 'codex-cli 0.177.3',
  opencode: '2.2.7',
  pi: '1.20.0',
  antigravity: '1.5.0',
  bottega: '0.3.11',
  codebuddy: '2.178.1',
  devin: '3000.12.57',
  dsh: '0.2.2-rc.5',
  factory: '1.12.1',
  grok: '1.0.89',
  kimi: '2.7.2-botiverse.1',
  muse: '1.4.25',
  qwen: '0.26.0',
  qoder: '1.1.78',
};

function stubRegistry(id, installation, calls) {
  const selected = runtimes.get(id);
  const runtime = {
    ...selected.runtime,
    installation: async () => installation,
    withPlacement: () => ({
      session: async (target, options) => {
        calls.push({ target, options });
        return { id: 'native-stub', dispose: async () => {} };
      },
    }),
  };
  return new Map([[id, { ...selected, runtime }]]);
}

test('the probe CLI covers all fifteen default runtimes without failing on missing installs', { timeout: 30000 }, async t => {
  const home = await mkdtemp(join(tmpdir(), 'kk-bridge-probe-home-'));
  const empty = await mkdtemp(join(tmpdir(), 'kk-bridge-probe-path-'));
  t.after(() => rm(home, { recursive: true, force: true }));
  t.after(() => rm(empty, { recursive: true, force: true }));
  const env = { PATH: empty, HOME: home, USERPROFILE: home, TMPDIR: home, TEMP: home };
  const runtimeIds = JSON.parse(await readFile(new URL('./runtime-ids.json', import.meta.url), 'utf8'));
  assert.deepEqual([...runtimes.keys()], runtimeIds);
  // The CLI must answer for every default runtime under an isolated PATH/HOME. Some OAR
  // fallbacks (for example system-wide /Applications bundles) live outside HOME and PATH,
  // so missing-install results are also asserted hermetically below.
  for (const id of runtimes.keys()) {
    const { stdout } = await execute(process.execPath, [main, '--probe', id], { cwd: home, env });
    const result = JSON.parse(stdout);
    assert.equal(result.runtime, id);
    assert.equal(typeof result.installed, 'boolean');
    if (id === 'bottega' && result.installed) {
      assert.equal(result.supported, true);
      assert.equal(result.version, 'bundled-oar-0.159.1');
      assert.equal(result.capabilities.steer, 'supported');
      assert.equal(result.capabilities.compact, false);
    }
  }
  for (const id of runtimes.keys()) {
    if (id === 'bottega') continue;
    const selected = runtimes.get(id);
    const registry = new Map([[id, { ...selected, runtime: { ...selected.runtime, installation: async () => ({ kind: 'not_found' }) } }]]);
    assert.deepEqual(await probe(id, registry), { runtime: id, installed: false }, `${id} missing-install probe`);
  }
});

test('probe reports the bundled OAR identity for bundled bottega', async () => {
  const calls = [];
  const registry = stubRegistry('bottega', { kind: 'available', via: 'bundled' }, calls);
  assert.deepEqual(await probe('bottega', registry), {
    runtime: 'bottega', installed: true, version: 'bundled-oar-0.159.1', supported: true,
    capabilities: { answer: false, steer: 'supported', compact: false, nativeAgent: false, permissionMode: 'native' },
  });
});

test('session variables stay out of discovery and cannot replace execution handles or PATH', async () => {
  const calls = [];
  const registry = stubRegistry('bottega', { kind: 'available', via: 'bundled' }, calls);
  const runtime = registry.get('bottega').runtime;
  const installation = runtime.installation;
  runtime.installation = options => {
    assert.equal(options.env.TEST_SESSION_ONLY, undefined);
    assert.equal(process.env.TEST_SESSION_ONLY, undefined);
    return installation(options);
  };
  await open({ runtime: 'bottega', cwd: '/work' }, registry, {
    TEST_SESSION_ONLY: 'fixture', PATH: 'wrong', KK_EXECUTION_HANDLE: 'wrong', KK_CLI: '/bin/kk-cli',
  });
  const { env } = calls[0].options;
  assert.equal(env.TEST_SESSION_ONLY, 'fixture');
  assert.equal(env.KK_CLI, '/bin/kk-cli');
  assert.ok(env.PATH === process.env.PATH && env.KK_EXECUTION_HANDLE === process.env.KK_EXECUTION_HANDLE);
});

test('open carries appendSystemPrompt with runtime resume and unsupported semantics', async () => {
  const supported = ['claude', 'codex', 'opencode', 'pi', 'antigravity', 'bottega', 'dsh', 'factory', 'grok', 'kimi', 'muse', 'qwen', 'qoder'];
  for (const id of supported) {
    const installation = id === 'bottega'
      ? { kind: 'available', via: 'bundled' }
      : { kind: 'available', via: 'executable', version: runtimeVersions[id], command: `/bin/${id}` };
    const calls = [];
    await open({ runtime: id, cwd: '/work', input: 'hello', appendSystemPrompt: 'SKILLS' }, stubRegistry(id, installation, calls));
    assert.equal(calls.length, 1, id);
    assert.equal(calls[0].options.appendSystemPrompt, 'SKILLS', id);

    const resumeCalls = [];
    await open({ runtime: id, cwd: '/work', input: 'hello', nativeSessionId: 'native-1', appendSystemPrompt: 'SKILLS' },
      stubRegistry(id, installation, resumeCalls));
    assert.equal(resumeCalls.length, 1, id);
    assert.equal(resumeCalls[0].options.appendSystemPrompt,
      id === 'factory' || id === 'grok' ? undefined : 'SKILLS', id);

    const plainCalls = [];
    await open({ runtime: id, cwd: '/work', input: 'hello', appendSystemPrompt: '' }, stubRegistry(id, installation, plainCalls));
    assert.equal(Object.hasOwn(plainCalls[0].options, 'appendSystemPrompt'), false, id);
  }
  for (const id of ['codebuddy', 'devin']) {
    const calls = [];
    const registry = stubRegistry(id, { kind: 'available', via: 'executable', version: runtimeVersions[id], command: `/bin/${id}` }, calls);
    await assert.rejects(open({ runtime: id, cwd: '/work', input: 'hello', appendSystemPrompt: 'SKILLS' }, registry),
      /appendSystemPrompt/);
    assert.equal(calls.length, 0);
  }
  for (const [id, version] of [['kimi', '2.7.2'], ['opencode', '2.0.29']]) {
    const calls = [];
    const registry = stubRegistry(id, { kind: 'available', via: 'executable', version, command: `/bin/${id}` }, calls);
    await assert.rejects(open({ runtime: id, cwd: '/work', input: 'hello', appendSystemPrompt: 'SKILLS' }, registry),
      /appendSystemPrompt/);
    assert.equal(calls.length, 0);
  }
  const v1 = [];
  await open({ runtime: 'opencode', cwd: '/work', input: 'hello', appendSystemPrompt: 'SKILLS' },
    stubRegistry('opencode', { kind: 'available', via: 'executable', version: '1.18.30', command: '/bin/opencode' }, v1));
  assert.equal(v1[0].options.appendSystemPrompt, 'SKILLS');
});

test('open refuses nativeAgent outside Claude and launchArgs refused by the runtime', async () => {
  for (const id of ['pi', 'dsh', 'bottega']) {
    const calls = [];
    const installation = id === 'bottega'
      ? { kind: 'available', via: 'bundled' }
      : { kind: 'available', via: 'executable', version: runtimeVersions[id], command: `/bin/${id}` };
    await assert.rejects(open({ runtime: id, cwd: '/work', input: 'hello', launchArgs: ['--flag'] },
      stubRegistry(id, installation, calls)), /launchArgs/);
    assert.equal(calls.length, 0);
  }
  const calls = [];
  await assert.rejects(open({ runtime: 'codex', cwd: '/work', input: 'hello', nativeAgent: 'agent' },
    stubRegistry('codex', { kind: 'available', via: 'executable', version: runtimeVersions.codex, command: '/bin/codex' }, calls)),
  /nativeAgent/);
  assert.equal(calls.length, 0);
});

test('the native bridge forwards appendSystemPrompt to the CLI on resume', { timeout: 10000 }, async t => {
  const cli = await fakeCLI(t, 'claude');
  const frames = await run(t, undefined, {
    ...cli, runtime: 'claude', nativeSessionId: 'saved-session', appendSystemPrompt: 'FROZEN SKILLS', type: 'compact',
  });
  assert.equal(frames.at(-1).type, 'ended');
  assert.equal(await readFile(join(cli.cwd, 'fixture-append-prompts'), 'utf8'), 'FROZEN SKILLS\n');
});

test('whole bridge preserves 100000 native fragments and 2000 completed calls across 2001 steps', { timeout: 60000 }, async t => {
  const frames = await run(t, 'stress');
  assert.equal(text(frames), 'x'.repeat(100000) + 'DONE');
  assert.equal(frames.filter(f => f.type === 'tool' && f.state === 'ended').length, 2000);
  const steps = frames.filter(f => f.type === 'step');
  assert.equal(steps.length, 2001);
  assert(steps.slice(0, -1).every(f => f.continues));
  assert.equal(steps.at(-1).continues, false);
  assertOrder(frames);
});

test('fresh session prefix is prepended once and omitted on a successful resume', async t => {
  const fresh = await run(t, 'hello', { freshSessionPrefix: 'history' });
  assert.equal(text(fresh), 'fixture:history\n\nhello:new');
  const resumed = await run(t, 'hello', { freshSessionPrefix: 'history', nativeSessionId: fresh[0].nativeSessionId });
  assert.equal(text(resumed), `fixture:hello:${fresh[0].nativeSessionId}`);
});

test('execution handles are redacted in streamed assistant and tool data', async t => {
  const frames = await run(t, 'fixture-handle', { env: { ...process.env, KK_EXECUTION_HANDLE: 'fixture-handle' } });
  assert.equal(text(frames), 'fixture:[redacted]:new');
  assert(!JSON.stringify(frames).includes('fixture-handle'));
});
