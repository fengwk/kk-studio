// Offline contract fixture: feeds OAR-shaped events and raw records through real bridge code.
import { serve } from './protocol.mjs';

const SESSION_ID = 'contract-session';
const LONG_CALL = `call_codex_${'x'.repeat(500)}`;
const TITLE = `${'T'.repeat(195)}${'🙂'.repeat(5)}`;
const ACTIVITY = `${'A'.repeat(195)}${'🙂'.repeat(5)}`;
const TEXT = `${'a'.repeat(16380)}${'\u0000'.repeat(4)}`;
const TOOL_INPUT = `${'b'.repeat(32764)}${'\u0000'.repeat(4)}`;
const TOOL_OUTPUT = `${'c'.repeat(16380)}${'\u0000'.repeat(4)}`;
const REPORT = `${'r'.repeat(16380)}${'\u0000'.repeat(4)}`;
const CHANGES = [
  { path: 'added.txt', kind: 'added' },
  { path: 'before.txt', kind: 'modified', moveTo: 'after.txt' },
  { path: 'deleted.txt', kind: 'deleted' },
  { path: 'unknown.txt', kind: 'unknown' },
  ...Array.from({ length: 36 }, (_, index) => ({ path: `extra-${index}.txt`, kind: 'added' })),
];

function contractSession() {
  const records = [];
  const rawListeners = new Set();
  const eventListeners = new Set();
  let seq = 0;
  const frame = (native, events, { agentPath = [] } = {}) => ({
    kind: 'frame', sessionId: SESSION_ID, agentPath, seq: seq++, receivedAt: 0,
    body: { type: 'contract', native, events },
  });
  const request = (id, type, native) => ({
    kind: 'request', sessionId: SESSION_ID, agentPath: [], seq: seq++, receivedAt: 0,
    id, direction: 'toApp', body: { kind: 'native', type, native },
  });
  const eventsOf = record => record.kind === 'frame'
    ? record.body.events.map(event => ({ ...event, sessionId: SESSION_ID, agentPath: record.agentPath, seq: record.seq, receivedAt: 0 }))
    : [{ kind: 'app_request', requestId: record.id, type: record.body.type, sessionId: SESSION_ID, agentPath: [], seq: record.seq, receivedAt: 0 }];
  const emit = record => {
    records.push(record);
    for (const listener of rawListeners) if (record.seq > listener.afterSeq) listener.observer(record);
    for (const listener of eventListeners) if (record.seq > listener.afterSeq) for (const event of eventsOf(record)) listener.observer(event);
  };
  const subscribe = (listeners, observer, afterSeq, project) => {
    const listener = { observer, afterSeq };
    for (const record of records) if (record.seq > afterSeq) for (const value of project(record)) listener.observer(value);
    listeners.add(listener);
    return () => listeners.delete(listener);
  };
  const script = [
    request('question-1', 'item/tool/requestUserInput', {
      questions: [{
        id: 'q1',
        question: 'Continue\u0000?',
        header: 'Head\u0000',
        options: [{ label: 'Yes\u0000', description: 'Desc\u0000' }],
        isOther: true,
        isSecret: false,
      }],
    }),
    frame({ type: 'contract/step' }, [
      { kind: 'model', model: 'contract-model' },
      { kind: 'effort', effort: 'high' },
      { kind: 'usage', usage: { tokens: { input: 100, output: 20, cacheRead: 10, cacheWrite: 5, reasoning: 7 } } },
      { kind: 'text_delta', text: TEXT, messageId: 'm1' },
      { kind: 'reasoning', content: { kind: 'text', text: 'think' }, messageId: 'm1' },
    ]),
    frame({ type: 'contract/tool-start' }, [
      { kind: 'tool_call_started', callId: LONG_CALL, tool: 'fileChange', input: TOOL_INPUT },
      { kind: 'tool_call_started', callId: 'call-fail', tool: 'commandExecution', input: 'false' },
      { kind: 'tool_call_started', callId: 'call-delta', tool: 'commandExecution' },
    ]),
    frame({ type: 'contract/tool-delta' }, [
      { kind: 'tool_call_input_delta', callId: 'call-delta', delta: 'l' },
      { kind: 'tool_call_progress', callId: 'call-delta', output: 'partial' },
      { kind: 'tool_call_input_delta', callId: 'call-delta', delta: 's' },
      { kind: 'tool_call_input', callId: 'call-delta', input: 'ls' },
    ]),
    request('native-approval', 'item/commandExecution/requestApproval', { itemId: 'call-delta', command: 'ls', reason: 'Needs\u0000 access' }),
    frame({ type: 'contract/approval-withdrawn' }, [{ kind: 'app_request_cancelled', requestId: 'native-approval' }]),
    frame({ type: 'contract/tool-ended' }, [
      { kind: 'tool_call_ended', callId: LONG_CALL, result: 'ok', exitCode: 0xC0000005, content: [
        { type: 'text', text: TOOL_OUTPUT },
        { type: 'image', mediaType: 'image/png', data: 'SECRET_BASE64' },
        { type: 'other', value: { secret: 'SECRET_OTHER' } },
      ], fileChanges: CHANGES },
      { kind: 'tool_call_ended', callId: 'call-fail', result: 'failed', exitCode: 1, content: [
        { type: 'text', text: 'failed output' },
      ] },
      { kind: 'tool_call_ended', callId: 'call-delta', result: 'ok', content: [] },
    ]),
    frame({ type: 'contract/task' }, [
      { kind: 'task_started', taskId: 'agent-task', taskType: 'agent', background: true, toolCallId: LONG_CALL, description: `${TITLE}${'🙂'.repeat(5)}`, model: 'task-model' },
      { kind: 'task_updated', taskId: 'agent-task', description: `${ACTIVITY}${'🙂'.repeat(5)}`, error: 'task\u0000error' },
      { kind: 'task_ended', taskId: 'agent-task', status: 'failed', output: REPORT },
    ]),
    frame({ type: 'tool_execution_end', toolCallId: LONG_CALL, result: { details: { job: { id: 'native-job', kind: 'subagent', summary: TITLE, agentType: 'researcher' } } } }, []),
    request('status-1', 'extension_ui_request', { method: 'setStatus', statusKey: 'pi-base:jobs', statusText: JSON.stringify({ v: 1, jobs: [{ id: 'native-job', kind: 'subagent', status: 'running', turns: 4, toolCalls: 6, activity: ACTIVITY, model: 'child-model' }] }) }),
    frame({ type: 'message_end', message: { role: 'custom', customType: 'pi-base-job-result', details: { jobs: [{ id: 'native-job', outcome: 'completed', report: REPORT }] } } }, []),
    frame({ type: 'contract/subagent-tool' }, [
      { kind: 'tool_call_started', callId: LONG_CALL, tool: 'fileChange', input: TOOL_INPUT },
      { kind: 'tool_call_ended', callId: LONG_CALL, result: 'ok', exitCode: 0, content: [{ type: 'text', text: TOOL_OUTPUT }], fileChanges: CHANGES },
    ], { agentPath: [LONG_CALL] }),
    frame({ type: 'contract/subagent-text' }, [
      { kind: 'reasoning', content: { kind: 'text', text: 'child\u0000thinks' } },
      { kind: 'text_delta', text: TEXT },
    ], { agentPath: [LONG_CALL, 'nested'] }),
    frame({ type: 'contract/compaction' }, [
      { kind: 'compaction_ended', outcome: 'completed', trigger: 'auto' },
      { kind: 'effort', effort: null },
    ]),
    frame({ type: 'contract/step2' }, [
      { kind: 'text_delta', text: 'second step', messageId: 'm2' },
    ]),
    frame({ type: 'contract/end' }, [
      { kind: 'turn_ended', outcome: { kind: 'completed', code: 'done', message: 'finished' } },
    ]),
  ];
  return {
    id: SESSION_ID,
    capabilities: { queue: { durable: false }, attribution: 'none', images: true },
    contextUsage: () => ({ value: { tokens: 123, contextWindow: 1000 } }),
    records: () => records,
    rawEvents: (observer, cursor) => subscribe(rawListeners, observer, cursor?.afterSeq ?? -1, record => [record]),
    events: (observer, options) => subscribe(eventListeners, observer, options?.cursor?.afterSeq ?? -1, eventsOf),
    prompt: async () => {
      setImmediate(() => { for (const record of script) emit(record); });
      return { kind: 'accepted' };
    },
    answerApproval: async () => ({ kind: 'answered', requestId: 'native-approval', seq: 0, response: {} }),
    answerQuestion: async () => ({ kind: 'answered', requestId: 'question-1', seq: 0, response: {} }),
    dispose: async () => {},
  };
}

serve(async () => contractSession(), { graceMillis: 1 });
