import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { mkdtemp, mkdir, writeFile, rm, chmod, copyFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, dirname, delimiter } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createInterface } from 'node:readline';
import { assertOrder } from './test-order.mjs';
const root = dirname(fileURLToPath(import.meta.url));
export async function scenario(runtime, input, onFrame, { realPi, extension, prepare, settings = {}, env: extraEnv = {}, entry = 'main.mjs', timeout = 30000 } = {}) {
  const home = await mkdtemp(join(tmpdir(), 'bridge-scenario-'));
  let child, timer;
  try {
    const bin = join(home, 'bin'), agent = join(home, 'agent');
    await mkdir(bin); await mkdir(agent); await mkdir(join(home, 'tmp'));
    const env = { PATH: [bin, dirname(process.execPath), process.env.PATH].join(delimiter), HOME: home, USERPROFILE: home, TMPDIR: join(home, 'tmp'), LANG: 'C.UTF-8',
      PI_CODING_AGENT_DIR: agent, KK_IPC_ADDR: '127.0.0.1:1', KK_EXECUTION_HANDLE: 'fixture-handle', ...extraEnv };
    if (runtime === 'pi') {
      const cli = fileURLToPath(new URL('./node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js', import.meta.url));
      const name = process.platform === 'win32' ? 'pi.cmd' : 'pi';
      const installed = realPi ?? (process.env.PATH ?? '').split(delimiter).map(directory => join(directory, name)).find(path => existsSync(path));
      const target = installed ? `"${installed}"` : `"${process.execPath}" "${cli}"`;
      const launcher = join(bin, name);
      await writeFile(launcher, process.platform === 'win32' ? `@${target} %*\r\n` : `#!/bin/sh\nexec ${target} "$@"\n`);
      await chmod(launcher, 0o700);
      await writeFile(join(agent, 'settings.json'), JSON.stringify({ radiusIntroShown: true, compaction: { enabled: false }, retry: { enabled: false }, extensions: [extension ?? join(root, 'pi-fixture.mjs')], defaultProvider: 'bridge-offline', defaultModel: 'fixture', ...settings }));
    } else if (runtime === 'claude' && !extraEnv.ANTHROPIC_BASE_URL) {
      await copyFile(join(root, 'fake-claude.mjs'), join(bin, 'claude')); await chmod(join(bin, 'claude'), 0o700);
      env.KK_FIXTURE_JOBS = '1';
      env.OAR_CLAUDE_BIN = join(bin, 'claude');
      if (process.platform === 'win32') {
        env.OAR_CLAUDE_BIN += '.cmd';
        await writeFile(env.OAR_CLAUDE_BIN, `@"${process.execPath}" "${join(bin, 'claude')}" %*\r\n`);
      }
    }
    await prepare?.(home, agent);
    child = spawn(process.execPath, [join(root, entry)], { cwd: home, env, stdio: ['pipe', 'pipe', 'pipe'], detached: process.platform !== 'win32' });
    let stderr = '';
    child.stderr.setEncoding('utf8').on('data', data => { stderr += data; });
    const exited = new Promise((resolve, reject) => { child.on('error', reject); child.on('close', code => resolve(code)); });
    const frames = [];
    let id = 1;
    const send = command => child.stdin.write(`${JSON.stringify({ id: ++id, ...command })}\n`);
    child.stdin.on('error', () => {});
    child.stdin.write(`${JSON.stringify({ type: 'start', id: 1, streamEpoch: 'scenario', plan: { runId: '9007199254740993', runtime, cwd: home, input } })}\n`);
    const reading = (async () => {
      for await (const line of createInterface({ input: child.stdout })) {
        const frame = JSON.parse(line); frames.push(frame); onFrame?.(frame, send, frames);
      }
      assert.equal(await exited, 0, stderr);
    })();
    await Promise.race([reading, new Promise((_, reject) => { timer = setTimeout(() => reject(new Error(`Scenario ${runtime}/${input} timed out: ${JSON.stringify(frames.slice(-5))} ${stderr}`)), timeout); })]);
    const stream = frames.filter(f => f.type !== 'result');
    assert.equal(stream[0].type, 'session', stderr);
    assert.equal(stream.at(-1).type, 'ended', stderr);
    assert.equal(stream.filter(f => f.type === 'ended').length, 1);
    assert.deepEqual(stream.map(f => f.seq), stream.map((_, i) => i + 1));
    assertOrder(frames);
    return frames;
  } finally {
    clearTimeout(timer);
    if (child?.pid) { try { process.kill(process.platform === 'win32' ? child.pid : -child.pid, 'SIGKILL'); } catch (error) { if (error.code !== 'ESRCH') throw error; } }
    await rm(home, { recursive: true, force: true });
  }
}
