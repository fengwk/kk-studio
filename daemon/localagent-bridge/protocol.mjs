import { createHash, randomUUID } from 'node:crypto';
import { createInterface } from 'node:readline';
import { awaitTurnEnd, userQuestionOf } from '@botiverse/oar/observe';
import { frameWriter } from './output.mjs';

const turnRecordBytes = 16 << 20;
const minRecordBytes = 1024;

function recordCost(record) {
  // OAR already caps retained native frame bodies. Charge requests, responses
  // and normalized frame events (including tool payloads, conservatively).
  const chargeable = record.kind === 'frame'
    ? { ...record, body: { ...record.body, native: null } } : record;
  return Math.max(minRecordBytes, Buffer.byteLength(JSON.stringify(chargeable)));
}

export function serve(open) {
  const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
  const controls = new Set();
  const commandIDs = new Set();
  let session;
  let started = false;
  let ending = false;
  let streamEpoch;
  const stopped = Promise.withResolvers();
  let seq = 0;
  const handle = process.env.KK_EXECUTION_HANDLE;
  const stdoutFailed = Promise.withResolvers();
  let outputBroken = false;
  const output = frameWriter(process.stdout, error => {
    outputBroken = true;
    stdoutFailed.resolve();
    console.error(error.message);
    process.exitCode = 1;
    finish();
    if (!started) process.exit(1);
  });
  const write = frame => output.write(`${JSON.stringify(frame, (_, value) =>
    handle && typeof value === 'string' ? value.replaceAll(handle, '[redacted]') : value)}\n`);
  const emit = (type, fields) => {
    if (type !== 'event' || !fields.event) {
      write({ type, streamEpoch, seq: ++seq, ...fields });
      return;
    }
    const event = fields.event;
    if (!['text_delta', 'reasoning'].includes(event.kind)) {
      write({ type, streamEpoch, seq: ++seq, event: sanitizeEvent(event) });
      return;
    }
    const target = event.kind === 'text_delta' ? event : event.content;
    const key = event.kind === 'text_delta' ? 'text' : 'text';
    if (target?.kind === 'text' || event.kind === 'text_delta') {
      const value = target?.[key];
      if (typeof value === 'string' && Buffer.byteLength(value) > 16 * 1024) {
        let part = '';
        let size = 0;
        for (const character of value) {
          const bytes = Buffer.byteLength(character);
          if (size && size + bytes > 16 * 1024) {
            write({ type, streamEpoch, seq: ++seq, event: sanitizeEvent(splitEvent(event, part)) });
            part = '';
            size = 0;
          }
          part += character;
          size += bytes;
        }
        if (part) write({ type, streamEpoch, seq: ++seq, event: sanitizeEvent(splitEvent(event, part)) });
        return;
      }
    }
    write({ type, streamEpoch, seq: ++seq, event: sanitizeEvent(event) });
  };

  function splitEvent(event, value) {
    if (event.kind === 'text_delta') return { ...event, text: value };
    return { ...event, content: { ...event.content, text: value } };
  }

  function boundedText(value, maxBytes) {
    if (typeof value !== 'string') return { text: '', truncated: false };
    let result = '';
    let size = 0;
    for (const character of value) {
      const bytes = Buffer.byteLength(character);
      if (size + bytes > maxBytes) return { text: result, truncated: true };
      result += character;
      size += bytes;
    }
    return { text: result, truncated: false };
  }

  function safeCallId(value) {
    if (typeof value !== 'string') return '';
    if (Buffer.byteLength(value) <= 256) return value;
    return `sha256:${createHash('sha256').update(value).digest('hex')}`;
  }

  function sanitizeContent(content) {
    const blocks = Array.isArray(content) ? content : typeof content === 'string' ? [{ type: 'text', text: content }] : [];
    let text = '';
    let images = 0;
    let other = 0;
    let truncated = false;
    let placeholderAdded = false;
    const placeholder = '[image omitted]';
    const hasImage = blocks.some(block => block?.type === 'image');
    const textLimit = hasImage ? 4096 - Buffer.byteLength(placeholder) : 4096;
    for (const block of blocks) {
      if (block?.type === 'text' && typeof block.text === 'string') {
        const preview = boundedText(block.text, textLimit - Buffer.byteLength(text));
        text += preview.text;
        truncated ||= preview.truncated;
      } else if (block?.type === 'image') {
        images++;
        if (!placeholderAdded) {
          text += placeholder;
          placeholderAdded = true;
        }
      } else {
        other++;
      }
    }
    return { text, images, other, truncated };
  }

  function sanitizeEvent(event) {
    const safe = {
      kind: event.kind,
      agentPath: Array.isArray(event.agentPath) ? event.agentPath.slice(0, 16).map(part => boundedText(String(part), 256).text) : [],
    };
    if (event.kind === 'text_delta') {
      safe.text = typeof event.text === 'string' ? event.text : '';
      if (typeof event.messageId === 'string') safe.messageId = boundedText(event.messageId, 256).text;
      if (typeof event.phase === 'string') safe.phase = boundedText(event.phase, 64).text;
      return safe;
    }
    if (event.kind === 'reasoning') {
      const content = event.content;
      safe.content = content?.kind === 'text'
        ? { kind: 'text', text: typeof content.text === 'string' ? content.text : '' }
        : { kind: boundedText(typeof content?.kind === 'string' ? content.kind : 'unknown', 64).text };
      if (typeof event.messageId === 'string') safe.messageId = boundedText(event.messageId, 256).text;
      return safe;
    }
    if (!['tool_call_started', 'tool_call_input', 'tool_call_ended'].includes(event.kind)) return event;
    const callId = safeCallId(event.callId);
    if (callId) safe.callId = callId;
    if (typeof event.tool === 'string') safe.tool = boundedText(event.tool, 256).text;
    if (typeof event.input === 'string') safe.input = boundedText(event.input, 1024).text;
    if (event.kind === 'tool_call_ended') {
      safe.result = ['ok', 'failed', 'success', 'error'].includes(event.result) ? event.result : 'unknown';
      safe.content = sanitizeContent(event.content);
      if (Number.isSafeInteger(event.exitCode)) safe.exitCode = event.exitCode;
      if (Array.isArray(event.fileChanges)) safe.fileChanges = event.fileChanges.slice(0, 4).map(change => ({
        path: boundedText(typeof change?.path === 'string' ? change.path : '', 256).text,
        status: boundedText(typeof change?.status === 'string' ? change.status : '', 32).text,
      }));
    }
    return safe;
  }
  const result = (id, outcome) => write({ type: 'result', id, outcome });
  const fail = error => finish('error', { code: 'operation_failed', message: error.message });

  function finish(type, fields) {
    if (ending) return;
    ending = true;
    stopped.resolve();
    if (type) emit(type, fields);
    lines.close();
    process.stdin.destroy();
  }

  lines.on('close', () => {
    // EOF is also the owner's stop signal if it leaves before a terminal frame.
    finish();
  });

  async function run(command) {
    const { id, plan } = command;
    let input = plan.input;
    streamEpoch = command.streamEpoch;
    let disposal;
    async function disposeSession() {
      try {
        await session?.dispose();
      } catch {
        console.error('OAR session disposal failed');
        process.exitCode = 1;
      }
    }
    try {
      try {
        session = await open(plan);
        if (plan.nativeSessionId && session.id !== plan.nativeSessionId) {
          throw new Error('runtime did not reopen the requested native session');
        }
      } catch (error) {
        // A failed open never reached prompt(). Keep fallback inside this same
        // supervised launch and never retry a failure during/after prompt().
        if (ending || command.type !== 'start' || !plan.nativeSessionId || !plan.freshSessionInput) throw error;
        await session?.dispose();
        session = undefined;
        if (ending) return;
        input = plan.freshSessionInput;
        session = await open({ ...plan, nativeSessionId: undefined, input });
      }
      if (ending) return;
      emit('session', { nativeSessionId: session.id, capabilities: {
        answer: typeof session.answerQuestion === 'function',
        steer: typeof session.steer === 'function' && command.type === 'start',
        compact: typeof session.compact === 'function',
      } });
      const afterSeq = session.records().at(-1)?.seq ?? -1;
      const cursor = { sessionId: session.id, afterSeq: -1 };
      let prompting = false;
      const nativeEnds = new Set();
      const unsubscribe = session.events(event => {
        if (ending) return;
        if (prompting && event.kind === 'turn_ended' && event.sessionId === session.id && event.agentPath.length === 0) {
          nativeEnds.add(event.outcome);
        } else {
          emit('event', { event });
        }
      }, { cursor });
      let charged = 0;
      // Register after events(): all projections of the crossing record go out
      // before the terminal error. Replay also charges records made at open.
      const unsubscribeRecords = session.rawEvents(record => {
        if (ending) return;
        if (record.seq > afterSeq && session.answerQuestion && record.kind === 'request' && record.direction === 'toApp' && record.body.kind === 'native') {
          const question = userQuestionOf(record.body.type, record.body.native);
          if (question) emit('question', { requestId: record.id, question });
        }
        try {
          charged += recordCost(record);
          if (charged <= turnRecordBytes) return;
          finish('error', { code: 'record_budget_exceeded', message: 'LocalAgent turn exceeded its OAR record budget' });
        } catch (error) {
          fail(error);
        }
        // Stop production without waiting for a potentially blocked control.
        // Scope exit is still settled independently by the Daemon.
        disposal = disposeSession();
      }, cursor);
      try {
        if (ending) return;
        if (command.type === 'compact') {
          if (!session.compact) throw new Error('runtime does not support manual compaction');
          const compacted = await Promise.race([session.compact(), stopped.promise]);
          if (compacted) {
            const { kind, code, reason } = compacted;
            finish('compact_ended', { outcome: { kind, code, reason } });
          }
        } else {
          prompting = true;
          const inputId = randomUUID();
          const admission = await Promise.race([session.prompt(input, { inputId }), stopped.promise]);
          if (!admission || ending) return;
          if (admission.kind !== 'accepted') throw new Error(admission.reason ?? admission.code ?? 'runtime refused input');
          result(id, { kind: admission.kind });
          const outcome = await Promise.race([awaitTurnEnd(session, afterSeq, inputId), stopped.promise]);
          // Only forward a root native end that the input-scoped reader attributed
          // to this input. Exit, release and pre-start drops can also end a wait.
          if (!outcome || ending) return;
          if (nativeEnds.has(outcome)) finish('turn_ended', { outcome });
          else if (outcome.kind === 'handled') finish('input_handled', { outcome });
          else finish('error', { code: 'no_turn_end', outcome });
        }
      } finally {
        unsubscribeRecords();
        unsubscribe();
      }
    } catch (error) {
      fail(error);
    } finally {
      if (!disposal) {
        // An abort can cause turn_ended before its acknowledgement resolves.
        await Promise.race([Promise.allSettled(controls), stdoutFailed.promise]);
      }
      await (disposal ?? disposeSession());
      await output.flush();
      // Node's built-in stdout can keep its fd open after destroy(). On the
      // failed path do not let an unread pipe keep the disposed bridge alive.
      if (outputBroken) process.exit(1);
    }
  }

  async function control(command) {
    const { id, type } = command;
    const rejected = code => result(id, { kind: 'rejected', code });
    if (ending || !session) return rejected('not_active');
    let dispatch;
    if (type === 'abort') dispatch = () => session.abort();
    else if (type === 'answer' && session.answerQuestion) dispatch = () => session.answerQuestion(command.requestId, command.answer);
    else if (type === 'steer' && session.steer) dispatch = () => session.steer(command.input);
    else return rejected('unsupported');
    let response;
    try {
      response = await dispatch();
    } catch {
      // The native command may already have been delivered.
      return result(id, { kind: 'unknown', code: 'operation_failed' });
    }
    // Never return a raw OAR record containing an answer or native request.
    const { kind, code, reason } = response;
    result(id, { kind, code, reason });
  }

  lines.on('line', line => {
    if (ending) return;
    let command;
    try {
      command = JSON.parse(line);
      if (!command || !Number.isSafeInteger(command.id) || command.id < 1) throw new Error('invalid command');
      if (!started && (!['start', 'compact'].includes(command.type) || !command.plan || !command.streamEpoch)) {
        throw new Error('expected start or compact with a plan');
      }
    } catch (error) {
      fail(error);
      return;
    }
    if (commandIDs.has(command.id)) {
      finish('error', { code: 'duplicate_command_id', message: `command ID ${command.id} was already used` });
      return;
    }
    commandIDs.add(command.id);
    if (!started) {
      started = true;
      void run(command);
    } else {
      const pending = control(command);
      controls.add(pending);
      void pending.finally(() => controls.delete(pending));
    }
  });
}
