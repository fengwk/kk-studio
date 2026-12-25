import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const execute = promisify(execFile);

test('recorded scenarios match current bridge output', { timeout: 120000 }, async () => {
  const { stdout } = await execute(process.execPath, [
    fileURLToPath(new URL('./record-scenarios.mjs', import.meta.url)),
    '--check',
  ]);
  assert.match(stdout, /scenarios\.json matches current bridge output/u);
});
