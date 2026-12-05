#!/usr/bin/env node
// Test-only stream-json executable. No accounts, vendor binary, or provider.
import assert from 'node:assert/strict';
import { createInterface } from 'node:readline';

if (process.argv[2] === '--version') {
  console.log('2.1.330 (Claude Code)');
} else {
  const args = process.argv.slice(2);
  const production = process.env.KK_IPC_ADDR !== '127.0.0.1:1';
  const sessionId = production
    ? args.find(arg => arg.startsWith('--session-id='))?.slice('--session-id='.length)
    : 'saved-session';
  if (production) {
    assert.match(process.env.KK_IPC_ADDR, /^127\.0\.0\.1:\d+$/u);
    assert.match(sessionId ?? '', /^[0-9a-f-]{36}$/u);
    assert(!args.some(arg => arg.startsWith('--resume')));
  } else {
    assert(args.includes('--resume=saved-session'));
    assert.equal(process.env.PATH.split(':')[0], process.cwd());
  }
  assert(args.includes('--agent=fixture-profile'));
  assert(/^(?:fixture-handle|compact-handle|[A-Za-z0-9_-]{43})$/.test(process.env.KK_EXECUTION_HANDLE));
  const send = frame => console.log(JSON.stringify(frame));
  for await (const line of createInterface({ input: process.stdin })) {
    const message = JSON.parse(line);
    if (message.type === 'control_request') {
      const replies = {
        initialize: { commands: [{ name: 'compact', builtin: true }] },
        get_status: { sections: [{ title: 'Session', rows: [{ label: 'Session ID', value: sessionId }] }] },
        get_usage: { session: { model_usage: {} } },
      };
      assert(Object.hasOwn(replies, message.request.subtype));
      send({ type: 'control_response', response: {
        subtype: 'success', request_id: message.request_id, response: replies[message.request.subtype],
      } });
    } else if (message.type === 'user' && process.env.KK_EXECUTION_HANDLE === 'compact-handle') {
      assert.deepEqual(message.message.content, [{ type: 'text', text: '/compact' }]);
      assert(message.uuid);
      send({ type: 'command_lifecycle', command_uuid: message.uuid, state: 'started' });
      send({ type: 'system', subtype: 'compact_boundary', compact_metadata: { trigger: 'manual' } });
      send({ type: 'result', subtype: 'success', is_error: false, user_message_uuid: message.uuid });
    } else if (message.type === 'user') {
      if (production) {
        assert.match(message.message.content[0].text, /^<system-reminder>[\s\S]*\n\nfixture input$/u);
      } else {
        assert.deepEqual(message.message.content, [{ type: 'text', text: 'fixture input' }]);
      }
      const text = production ? 'fixture text' : `fixture text ${process.env.KK_EXECUTION_HANDLE}`;
      send({ type: 'assistant', message: { id: 'm1', content: [{ type: 'text', text }] } });
      send({ type: 'control_request', request_id: 'native-question', request: {
        subtype: 'can_use_tool', tool_name: 'AskUserQuestion', input: { questions: [{ question: 'Continue?' }] },
      } });
    } else {
      assert.equal(message.type, 'control_response');
      assert.equal(message.response.request_id, 'native-question');
      assert.equal(message.response.response.updatedInput.answers['Continue?'], 'Yes');
      send({ type: 'result', subtype: 'success', is_error: false });
    }
  }
}
