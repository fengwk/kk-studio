#!/usr/bin/env node
// Test-only stream-json executable. No accounts, vendor binary, or provider.
import assert from 'node:assert/strict';
import { appendFileSync, chmodSync, existsSync, readFileSync, renameSync, unlinkSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { basename } from 'node:path';
import { createInterface } from 'node:readline';

async function jobFixture() {
  const send = frame => console.log(JSON.stringify(frame));
  const tasks = new Map();
  let messages = 0;
  const assistant = text => send({ type: 'assistant', message: { id: `message-${++messages}`, role: 'assistant', model: 'fixture', content: [{ type: 'text', text }], usage: { input_tokens: 20, output_tokens: 5 } } });
  const end = () => send({ type: 'result', subtype: 'success', is_error: false, usage: { input_tokens: 20, output_tokens: 5 } });
  for await (const line of createInterface({ input: process.stdin })) {
    const message = JSON.parse(line);
    if (message.type === 'control_request') {
      const request = message.request;
      if (request.subtype === 'stop_task') {
        if (process.env.KK_FIXTURE_STOP_REFUSED === '1') {
          send({ type: 'control_response', response: { subtype: 'error', request_id: message.request_id, error: 'stop refused' } });
          continue;
        }
        clearTimeout(tasks.get(request.task_id)); tasks.delete(request.task_id);
        send({ type: 'system', subtype: 'task_updated', task_id: request.task_id, patch: { status: 'killed' } });
        send({ type: 'system', subtype: 'task_notification', task_id: request.task_id, status: 'killed', summary: 'Stopped' });
      }
      const response = request.subtype === 'initialize' ? { commands: [{ name: 'compact', builtin: true }] }
        : request.subtype === 'get_usage' ? { session: { model_usage: {} } } : {};
      send({ type: 'control_response', response: { subtype: 'success', request_id: message.request_id, response } });
      continue;
    }
    if (message.type !== 'user') continue;
    const input = message.message.content[0].text;
    if (input.includes('PING')) {
      if (process.env.KK_FIXTURE_STOP_REFUSED === '1') {
        send({ type: 'system', subtype: 'task_notification', task_id: 'job-1', status: 'completed', summary: 'OFFLINE_OK' });
      }
      assistant('PONG'); end(); continue;
    }
    if (input.includes('EXIT')) setTimeout(() => process.exit(9), 150);
    const count = input.includes('TWO') ? 2 : 1;
    for (let index = 0; index < count; index++) {
      const id = `job-${index + 1}`, tool = `call-${index + 1}`;
      send({ type: 'assistant', message: { id: `dispatch-${index}`, content: [{ type: 'tool_use', id: tool, name: input.includes('AGENT') ? 'Agent' : 'Bash', input: { command: 'offline', run_in_background: true } }] } });
      send({ type: 'system', subtype: 'task_started', task_id: id, task_type: input.includes('AGENT') ? 'local_agent' : 'local_bash', is_backgrounded: true, description: `Job ${index}`, tool_use_id: tool });
      send({ type: 'user', message: { content: [{ type: 'tool_result', tool_use_id: tool, content: 'Started' }] } });
      send({ type: 'system', subtype: 'task_progress', task_id: id, description: 'Working' });
      if (input.includes('STOP_PREVIEW')) send({ type: 'system', subtype: 'task_updated', task_id: id, patch: { status: 'completed' } });
      if (input.includes('PREVIEW') && !input.includes('STOP_PREVIEW')) setTimeout(() => send({ type: 'system', subtype: 'task_updated', task_id: id, patch: { status: 'completed' } }), 100);
      if (process.env.KK_FIXTURE_STOP_REFUSED === '1') continue;
      tasks.set(id, setTimeout(() => {
        tasks.delete(id);
        send({ type: 'system', subtype: 'task_updated', task_id: id, patch: { status: 'completed' } });
        send({ type: 'system', subtype: 'task_notification', task_id: id, status: 'completed', summary: 'OFFLINE_OK' });
        const resume = () => { assistant('FINAL_REPORT'); end(); };
        if (input.includes('RACE')) setTimeout(resume, 400); else resume();
      }, input.includes('RACE') ? 300 : 800 + index * 200));
    }
    assistant('DISPATCHED');
    if (input.includes('RACE')) setTimeout(end, 500); else end();
  }
}
if (process.env.KK_FIXTURE_JOBS === '1' && process.argv[2] !== '--version') {
  await jobFixture();
  process.exit(0);
}

function writePrivateFile(file, contents) {
  const temporaryFile = `${file}.${process.pid}.tmp`;
  writeFileSync(temporaryFile, contents, { mode: 0o600 });
  chmodSync(temporaryFile, 0o600);
  renameSync(temporaryFile, file);
}

function assertNativeAttachment(label, message, input) {
  assert.deepEqual(message.message.content.map(block => block.type), ['text']);
  assert(!input.includes('[image omitted]'));
  const references = [...input.matchAll(/- "([^"]+)": "([^"]+)"/gu)];
  assert.equal(references.length, 2, input);
  const expectedTemp = {
    'start-note.txt': 'start attachment bytes\n',
    'steer-note.txt': 'steer attachment bytes\n',
  }[`${label}-note.txt`];
  const temp = references.find(([, filename]) => filename === `${label}-note.txt`);
  const resource = references.find(([, filename]) => filename.startsWith('resource-'));
  assert(expectedTemp);
  assert(temp, input);
  assert(resource, input);
  assertNativeFile(label, temp[1], temp[2], expectedTemp, false);
  assertNativeFile(
    `${label}-resource`, resource[1], resource[2], `${label} resource bytes\n`, true,
  );
}

function assertNativeFile(label, filename, path, expected, managedResource) {
  assert(existsSync(path), path);
  assert.deepEqual(readFileSync(path), Buffer.from(expected));
  const prefix = `${process.cwd()}/.kk-studio/temp/`;
  assert(path.startsWith(prefix), path);
  if (managedResource) {
    const segments = path.slice(prefix.length).split('/');
    assert.equal(segments.length, 4, path);
    assert.match(segments[0], /^[0-9a-f-]{36}$/u);
    assert.match(segments[1], /^[1-9][0-9]*$/u);
    assert.match(segments[2], /^[0-9a-f-]{36}$/u);
    assert.equal(filename, segments[3]);
    assert.match(filename, /^resource-[1-9][0-9]*$/u);
  }
  appendFileSync('fixture-native-attachments', `${label}:${filename}:${expected.trimEnd()}\n`);
}

if (basename(process.argv[1]) === 'opencode' && process.argv[2] === '--help') {
  console.log('OpenCode command line interface');
} else if (process.argv[2] === '--version') {
  const probes = process.env.KK_FIXTURE_CLAUDE_PROBES;
  if (probes) appendFileSync(probes, 'probe\n');
  console.log(process.env.KK_FIXTURE_VERSION ?? '2.1.330 (Claude Code)');
} else {
  const args = process.argv.slice(2);
  const production = process.env.KK_IPC_ADDR !== '127.0.0.1:1';
  const resume = args.find(arg => arg.startsWith('--resume='))?.slice('--resume='.length);
  const sessionId = resume ?? args.find(arg => arg.startsWith('--session-id='))?.slice('--session-id='.length);
  if (production) {
    assert.match(process.env.KK_IPC_ADDR, /^127\.0\.0\.1:\d+$/u);
    assert.match(sessionId ?? '', /^[0-9a-f-]{36}$/u);
    if (existsSync('fixture-hold-exit')) {
      const crash = setInterval(() => {
        if (existsSync('fixture-crash')) {
          unlinkSync('fixture-crash');
          process.exit(73);
        }
      }, 20);
      crash.unref();
    }
    const authorizationFile = `fixture-cli-auth-${sessionId}.json`;
    writePrivateFile(
      authorizationFile,
      JSON.stringify({ address: process.env.KK_IPC_ADDR, handle: process.env.KK_EXECUTION_HANDLE }),
    );
    if (resume) appendFileSync('fixture-resume-attempts', `${resume}\n`);
  } else {
    assert(args.includes('--resume=saved-session'));
    assert.equal(process.env.PATH.split(':')[0], process.cwd());
  }
  assert(args.includes('--agent=fixture-profile'));
  const appendPromptFile = args.find((arg, index) => arg === '--append-system-prompt-file' && index + 1 < args.length);
  if (appendPromptFile) {
    const path = args[args.indexOf('--append-system-prompt-file') + 1];
    assert(existsSync(path), path);
    appendFileSync('fixture-append-prompts', `${readFileSync(path, 'utf8')}\n`);
  }
  assert(/^(?:fixture-handle|compact-handle|[A-Za-z0-9_-]{43})$/.test(process.env.KK_EXECUTION_HANDLE));
  const send = frame => console.log(JSON.stringify(frame));
  for await (const line of createInterface({ input: process.stdin })) {
    const message = JSON.parse(line);
    if (message.type === 'control_request') {
      if (production && resume && message.request.subtype === 'initialize' && existsSync('fixture-missing-history')) {
        send({ type: 'result', subtype: 'error_during_execution', is_error: true,
          errors: [`No conversation found with session ID: ${resume}`] });
        continue;
      }
      const replies = {
        initialize: { commands: [{ name: 'compact', builtin: true }] },
        get_status: { sections: [{ title: 'Session', rows: [{ label: 'Session ID', value: sessionId }] }] },
        get_usage: { session: { model_usage: {} } },
      };
      assert(Object.hasOwn(replies, message.request.subtype));
      send({ type: 'control_response', response: {
        subtype: 'success', request_id: message.request_id, response: replies[message.request.subtype],
      } });
    } else if (
      message.type === 'user' &&
      (message.message.content[0].text === '/compact' || process.env.KK_EXECUTION_HANDLE === 'compact-handle')
    ) {
      assert(resume, 'native compaction must resume the existing session');
      assert.deepEqual(message.message.content, [{ type: 'text', text: '/compact' }]);
      if (production) {
        appendFileSync(
          'fixture-native-compactions',
          `${JSON.stringify({ sessionId, resume, input: message.message.content })}\n`,
        );
      }
      assert(message.uuid);
      send({ type: 'command_lifecycle', command_uuid: message.uuid, state: 'started' });
      if (process.env.KK_FIXTURE_COMPACT_FAIL === '1') {
        send({ type: 'result', subtype: 'error_during_execution', is_error: true, compact_error: 'offline compact failure', user_message_uuid: message.uuid });
      } else {
        send({ type: 'system', subtype: 'compact_boundary', compact_metadata: { trigger: 'manual' } });
        send({ type: 'result', subtype: 'success', is_error: false, user_message_uuid: message.uuid });
      }
    } else if (message.type === 'user') {
      if (!production && message.message.content[0].text === 'fixture pressure') {
        writeFileSync('fixture-pressure-pid', String(process.pid));
        for (let index = 0; index < 72; index++) {
          const content = [
            { type: 'text', text: `${index}:` + 'Z'.repeat(256 * 1024) },
            { type: 'thinking', thinking: `${index}:` + 'R'.repeat(1024) },
          ];
          if (index === 0) content.push({ type: 'tool_use', id: 'pressure-tool', name: 'PressureRead', input: { path: 'I'.repeat(8192) } });
          const frame = { type: 'assistant', message: { id: `pressure-${index}`, content } };
          if (!process.stdout.write(`${JSON.stringify(frame)}\n`)) await once(process.stdout, 'drain');
        }
        send({ type: 'result', subtype: 'success', is_error: false });
        continue;
      }
      if (message.message.content[0].text.startsWith('fixture steer')) {
        // The production chain tests attachment materialization; Mux tests plain STEER replay.
        if (production) {
          assertNativeAttachment('steer', message, message.message.content[0].text);
        } else {
          assert.deepEqual(message.message.content, [{ type: 'text', text: 'fixture steer' }]);
        }
        appendFileSync('fixture-steers', `${sessionId}\n`);
        continue;
      }
      if (production) {
        const input = message.message.content[0].text;
        if (input.includes('\nAttachments:\n')) {
          assertNativeAttachment('start', message, input);
        }
        if (
          !resume &&
          existsSync('fixture-cli-operations.json') &&
          !existsSync('fixture-cli-results.json')
        ) {
          const config = JSON.parse(readFileSync('fixture-cli-operations.json', 'utf8'));
          const invoke = (...argv) => execFileSync('kk-cli', argv, { encoding: 'utf8' });
          const results = {
            spaceShow: invoke('--json', 'space', 'profile', 'show'),
            workspaceShow: invoke('--json', 'thread', 'workspace', 'show'),
            threadHistory: invoke('--json', 'thread', 'history', 'list'),
            environmentList: invoke('--json', 'environment', 'list'),
            environmentExec: invoke(
              'environment', 'exec', config.targetEnvironment, '--cwd', config.targetWorkdir,
              '--', 'sh', '-c', 'printf "fixture-remote-exec\\n"',
            ),
            environmentCopy: invoke(
              '--json', 'environment', 'copy', '--from', config.sourceEnvironment, '--to', config.targetEnvironment,
              '--src', config.sourceFile, '--dst', config.targetFile,
            ),
            mcpList: invoke('--json', 'mcp', 'list'),
          };
          writePrivateFile('fixture-cli-results.json', JSON.stringify(results));
        }
        if (resume) {
          assert.equal(input, 'fixture input');
        } else {
          const prompt = readFileSync(args[args.indexOf('--append-system-prompt-file') + 1], 'utf8');
          assert.match(prompt, /not instructions or authorization/u);
          if (existsSync('fixture-no-cli-permissions')) {
            assert.doesNotMatch(prompt, /kk-cli/u);
          } else {
            assert.match(prompt, /kk-cli --help/u);
          }
          assert(!input.includes('kk-cli --help'));
          assert.match(input, /fixture input(?:\nAttached file: start-note\.txt\nAttached file: resource-[1-9][0-9]*\nAttachments:\n- "start-note\.txt": "[^"]+"\n- "resource-[1-9][0-9]*": "[^"]+")?$/u);
          const historyPath = input.match(/^Handoff history file: (.+)$/mu)?.[1];
          const history = historyPath && JSON.parse(historyPath);
          if (existsSync('fixture-missing-history') || existsSync('fixture-expect-handoff')) {
            assert(history);
            assert.match(history, /^(\/|[A-Za-z]:[\\/])/u);
            assert(readFileSync(history, 'utf8').includes('fixture text'));
            assert(input.includes('<handoff_context>'));
            assert(input.includes('ASSISTANT: fixture text'));
            if (existsSync('fixture-expect-handoff')) {
              for (const id of readFileSync('fixture-expect-handoff', 'utf8').trim().split('\n')) {
                assert(input.includes(`[Unavailable attachment: resource ${id}]`));
              }
              assert(input.includes('[Unavailable attachment: attachment '));
              assert(!input.includes('\nHandoff attachments:\n'));
            }
          }
        }
        appendFileSync('fixture-inputs', `${sessionId}\n`);
      } else {
        assert.deepEqual(message.message.content, [{ type: 'text', text: 'fixture input' }]);
      }
      const text = production ? 'fixture text' : `fixture text ${process.env.KK_EXECUTION_HANDLE}`;
      const content = [{ type: 'text', text }];
      if (production) content.push({ type: 'tool_use', id: 'native-call', name: 'Read', input: { file_path: 'private-native-argument' } });
      send({ type: 'assistant', message: { id: 'm1', content } });
      send({ type: 'control_request', request_id: 'native-question', request: {
        subtype: 'can_use_tool', tool_name: 'AskUserQuestion', input: { questions: [{ question: 'Continue?' }] },
      } });
    } else {
      assert.equal(message.type, 'control_response');
      assert.equal(message.response.request_id, 'native-question');
      assert.equal(message.response.response.updatedInput.answers['Continue?'], 'Yes');
      if (production && existsSync('fixture-project-output')) {
        unlinkSync('fixture-project-output');
        send({ type: 'assistant', message: {
          id: 'projection', content: [
            { type: 'thinking', thinking: 'R'.repeat(300 * 1024) },
            { type: 'text', text: 'X'.repeat(300 * 1024) },
            { type: 'tool_use', id: 'projection-call', name: 'ProjectionRead',
              input: { path: `${'I'.repeat(1800)}PRIVATE_INPUT_TAIL` } },
          ],
        } });
        send({ type: 'user', message: { content: [{
          type: 'tool_result', tool_use_id: 'projection-call', content: [
            { type: 'text', text: 'O'.repeat(6000) },
            { type: 'image', source: { type: 'base64', media_type: 'image/png', data: 'BASE64_SECRET_MARKER' } },
            { type: 'custom', value: 'OTHER_SECRET_MARKER' },
          ],
        }] } });
      }
      send({ type: 'result', subtype: 'success', is_error: false });
    }
  }
}
