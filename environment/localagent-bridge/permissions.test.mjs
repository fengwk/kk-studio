import assert from 'node:assert/strict';
import { test } from 'node:test';
import { open, permissionMode, runtimes } from './runtime.mjs';
test('permission estimates use only verified OAR policies and respect explicit modes', () => {
  for (const id of runtimes.keys()) assert.equal(permissionMode(id), id === 'claude' ? 'bypass' : id === 'pi' ? 'prompts_denied' : 'native', id);
  for (const args of [['--permission-mode', 'plan'], ['--permission-mode=default'], ['--dangerously-skip-permissions'], ['--settings', '/settings.json']]) assert.equal(permissionMode('claude', args), 'native');
});
test('runtimes with a verified request path ask the host by default', () => {
  assert.equal(permissionMode('claude', [], { refusedSessionOptions: {} }), 'approval');
  assert.equal(permissionMode('claude', [], { refusedSessionOptions: { approvals: 'too old' } }), 'bypass');
  assert.equal(permissionMode('claude', ['--permission-mode=plan'], { refusedSessionOptions: {} }), 'native');
});
test('a plan that needs approvals never opens a runtime without them', async () => {
  const opened = [];
  const registry = refusedSessionOptions => new Map([['fake', { runtime: {
    installation: async () => ({ kind: 'available', via: 'bundled' }),
    sessionCapabilities: () => ({ refusedSessionOptions }),
    withPlacement: () => ({ session: async (_, options) => { opened.push(options.approvals); return {}; } }),
  } }]]);
  const plan = { runtime: 'fake', cwd: '/', approvals: true };
  await assert.rejects(open(plan, registry({ approvals: 'no request path' })), /approvals are not supported by fake: no request path/);
  await assert.rejects(open(plan, registry(undefined)), /undeclared/);
  await open(plan, registry({}));
  await open({ ...plan, approvals: false }, registry({}));
  assert.deepEqual(opened, ['host', undefined]);
});
