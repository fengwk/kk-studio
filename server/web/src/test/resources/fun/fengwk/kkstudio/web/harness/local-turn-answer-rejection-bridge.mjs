#!/usr/bin/env node
// Test-only proxy that injects one deterministic native answer rejection before forwarding later answers.
import { appendFileSync, existsSync, unlinkSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const directory = dirname(fileURLToPath(import.meta.url));
const bridge = spawn(
  process.execPath,
  [join(directory, 'bridge-production.mjs'), ...process.argv.slice(2)],
  { cwd: process.cwd(), env: process.env, stdio: ['pipe', 'pipe', 'inherit'] },
);
const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
const heldAnswers = new Set();
let fixtureCwd = process.cwd();
bridge.stdout.pipe(process.stdout, { end: false });

input.on('line', line => {
  const command = JSON.parse(line);
  if (command.type === 'start' || command.type === 'compact') {
    // The Go host runs the bridge from its installed bundle directory; fixtures belong to the
    // authorized turn's cwd, which the bridge receives in the start plan.
    fixtureCwd = command.plan.cwd;
    const starts = join(fixtureCwd, 'fixture-starts');
    if (command.type === 'start' && existsSync(starts)) {
      appendFileSync(starts, `${command.plan.nativeSessionId ?? 'fresh'}\n`);
    }
    if (command.type === 'compact') {
      const { model, effort, nativeSessionId } = command.plan;
      appendFileSync(join(fixtureCwd, 'fixture-compact-plan'), JSON.stringify({ type: command.type, model, effort, nativeSessionId }));
    }
  }
  if (command.type === 'steer' && command.input === 'fixture unknown steer') {
    appendFileSync(join(fixtureCwd, 'fixture-steer-fault'), 'unknown\n');
    process.stdout.write(`${JSON.stringify({
      type: 'result', id: command.id, outcome: { kind: 'unknown' },
    })}\n`);
    return;
  }
  if (command.type === 'answer') {
    const rejectOnce = join(fixtureCwd, 'fixture-reject-next-native-answer');
    const holdOnce = join(fixtureCwd, 'fixture-hold-next-native-answer');
    const releaseHeld = join(fixtureCwd, 'fixture-release-native-answer');
    const answerCalls = join(fixtureCwd, 'fixture-native-answer-control-calls');
    if (existsSync(holdOnce)) {
      unlinkSync(holdOnce);
      appendFileSync(answerCalls, `held:${command.requestId}\n`);
      const release = setInterval(() => {
        if (!existsSync(releaseHeld)) {
          return;
        }
        unlinkSync(releaseHeld);
        clearInterval(release);
        heldAnswers.delete(release);
        appendFileSync(answerCalls, `forwarded:${command.requestId}\n`);
        bridge.stdin.write(`${line}\n`);
      }, 10);
      heldAnswers.add(release);
      return;
    }
    const result = existsSync(rejectOnce) ? 'rejected' : 'forwarded';
    appendFileSync(answerCalls, `${result}:${command.requestId}\n`);
    if (result === 'rejected') {
      unlinkSync(rejectOnce);
      process.stdout.write(
        `${JSON.stringify({
          type: 'result',
          id: command.id,
          outcome: { kind: 'rejected', code: 'fixture_rejected' },
        })}\n`,
      );
      return;
    }
  }
  bridge.stdin.write(`${line}\n`);
});

input.on('close', () => bridge.stdin.end());
bridge.on('error', error => {
  console.error(error.message);
  process.exitCode = 1;
});
bridge.on('close', code => {
  for (const timer of heldAnswers) clearInterval(timer);
  heldAnswers.clear();
  input.close();
  process.stdin.destroy();
  process.exitCode = code ?? 1;
  // Keep the daemon-owned process alive after forwarding all production bridge frames.
  const hold = join(fixtureCwd, 'fixture-hold-exit');
  if (existsSync(hold)) {
    appendFileSync(join(fixtureCwd, 'fixture-exit-held'), 'closed\n');
    const release = setInterval(() => {
      if (!existsSync(hold)) {
        clearInterval(release);
        process.stdout.write('', () => process.exit(process.exitCode));
      }
    }, 20);
    setTimeout(() => process.exit(74), 60000).unref();
  }
});
