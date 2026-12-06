#!/usr/bin/env node
// Test-only ACP executable. Advertises OpenCode v2 without the optional steering extension.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { appendFileSync, existsSync } from 'node:fs';
import { createInterface } from 'node:readline';
import { setTimeout } from 'node:timers/promises';

if (process.argv[2] === '--version') {
  console.log('2.2.7');
} else if (process.argv[2] === '--help') {
  console.log('OpenCode command line interface');
} else {
  assert.equal(process.argv[2], 'acp');
  const lines = createInterface({ input: process.stdin });
  const send = message => console.log(JSON.stringify({ jsonrpc: '2.0', ...message }));
  for await (const line of lines) {
    const { id, method, params } = JSON.parse(line);
    if (method === 'initialize') {
      send({ id, result: { protocolVersion: 1, agentCapabilities: {}, authMethods: [] } });
    } else if (method === 'session/new' || method === 'session/load' || method === 'session/resume') {
      send({ id, result: { sessionId: randomUUID() } });
    } else if (method === 'session/prompt') {
      const text = params.prompt[0].text;
      const input = text.split('\n\n').at(-1);
      appendFileSync('fixture-acp-inputs', `${input}\n`);
      if (input === 'fixture input') {
        while (!existsSync('fixture-release-acp')) await setTimeout(25);
      }
      send({ method: 'session/update', params: {
        sessionId: params.sessionId,
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'ACP complete' } },
      } });
      send({ id, result: { stopReason: 'end_turn' } });
    } else {
      assert.fail(`Unexpected ACP request ${method}`);
    }
  }
}
