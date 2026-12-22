import assert from 'node:assert/strict';
import { test } from 'node:test';
import { permissionMode, runtimes } from './runtime.mjs';
test('permission estimates use only verified OAR policies and respect explicit modes', () => {
  for (const id of runtimes.keys()) assert.equal(permissionMode(id), id === 'claude' ? 'bypass' : id === 'pi' ? 'prompts_denied' : 'native', id);
  for (const args of [['--permission-mode', 'plan'], ['--permission-mode=default'], ['--dangerously-skip-permissions'], ['--settings', '/settings.json']]) assert.equal(permissionMode('claude', args), 'native');
});
