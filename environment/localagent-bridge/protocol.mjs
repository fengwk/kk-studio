import { randomUUID } from 'node:crypto';
import { awaitTurnEnd, userQuestionOf } from '@botiverse/oar/observe';
import { frameWriter } from './output.mjs';
import { Steps } from './steps.mjs';
import { Jobs } from './jobs.mjs';
import { CodexChildren } from './codex-children.mjs';
import { Subagents } from './subagents.mjs';
import { Approvals } from './approvals.mjs';
import { Convergence } from './convergence.mjs';
import { control } from './controls.mjs';
import { Metrics, outcomeOf } from './frames.mjs';

export const MAX_FRAME_BYTES = 8 << 20;

export function encodeFrame(frame, handle) {
  return JSON.stringify(frame, (_, value) => value === null ? undefined : handle && typeof value === 'string' ? value.replaceAll(handle, '[redacted]') : value);
}

export function serve(open, options = {}) {
  const input = options.input ?? process.stdin;
  const stdout = options.output ?? process.stdout;
  const maxInputBytes = options.maxInputBytes ?? MAX_FRAME_BYTES;
  const maxOutputBytes = options.maxOutputBytes ?? MAX_FRAME_BYTES;
  const setExitCode = options.exit ?? (code => { process.exitCode = code; });
  const forceExit = options.forceExit ?? (code => process.exit(code));
  const logError = options.onError ?? (message => console.error(message));
  const onSettled = options.onSettled;
  const baseSetTimer = options.setTimer ?? setTimeout;

  const stopped = Promise.withResolvers();
  const commands = new Set(), controls = new Set();
  let session, steps, jobs, children, subagents, approvals, convergence, epoch, started = false, ending = false, seq = 0, outputBroken = false, settled = false;
  let unsubscribe, unsubscribeEvents;
  const handle = process.env.KK_EXECUTION_HANDLE;
  const sensitive = [handle];
  function errorMessage(error, fallback) {
    const message = error instanceof Error ? error.message : error;
    if (typeof message !== 'string' || !message || sensitive.some(value => value && message.includes(value))) return fallback;
    return message;
  }

  const settle = () => {
    if (settled) return;
    settled = true;
    onSettled?.();
  };

  const output = frameWriter(stdout, error => {
    outputBroken = true;
    logError(errorMessage(error, 'bridge stdout failed'));
    setExitCode(1);
    finish({ kind: 'failed', code: 'output_failed' });
    if (!started) {
      settle();
      forceExit(1);
    }
  }, maxOutputBytes);

  function write(frame) {
    let encoded;
    try {
      encoded = `${encodeFrame(frame, handle)}\n`;
    } catch (error) {
      if (ending) {
        outputBroken = true;
        logError(errorMessage(error, 'bridge frame encoding failed'));
        setExitCode(1);
        return;
      }
      failFatal('output_failed', error);
      return;
    }
    if (Buffer.byteLength(encoded) >= maxOutputBytes) {
      if (ending) {
        outputBroken = true;
        logError('bridge terminal frame exceeded output limit');
        setExitCode(1);
        return;
      }
      failFatal('frame_too_large', 'bridge output frame limit exceeded');
      return;
    }
    output.write(encoded);
  }

  const emit = (type, fields = {}) => write({ type, streamEpoch: epoch, seq: ++seq, ...fields });
  const result = (id, outcome) => write({ type: 'result', id, outcome });

  function detachObservers() {
    const first = unsubscribe;
    const second = unsubscribeEvents;
    unsubscribe = undefined;
    unsubscribeEvents = undefined;
    for (const fn of [first, second]) {
      if (!fn) continue;
      try {
        fn();
      } catch (error) {
        logError(errorMessage(error, 'OAR observer unsubscribe failed'));
        setExitCode(1);
      }
    }
  }

  function finish(outcome) {
    if (ending) return;
    ending = true;
    detachObservers();
    try { convergence?.dispose(); } catch (error) { logError(errorMessage(error, 'convergence disposal failed')); setExitCode(1); }
    try { subagents?.finish(outcome?.kind === 'aborted'); } catch (error) { logError(errorMessage(error, 'subagent finalization failed')); setExitCode(1); }
    try { jobs?.flushPending(); } catch (error) { logError(errorMessage(error, 'job flush failed')); setExitCode(1); }
    try {
      for (const job of jobs?.live ?? []) jobs.update(job.jobId, { status: outcome?.kind === 'aborted' ? 'CANCELLED' : 'UNKNOWN' }, false);
    } catch (error) { logError(errorMessage(error, 'job finalization failed')); setExitCode(1); }
    try { children?.dispose(); } catch (error) { logError(errorMessage(error, 'child disposal failed')); setExitCode(1); }
    try { jobs?.dispose(); } catch (error) { logError(errorMessage(error, 'job disposal failed')); setExitCode(1); }
    try { steps?.close(false); } catch (error) { logError(errorMessage(error, 'step finalization failed')); setExitCode(1); }
    if (!outputBroken) emit('ended', { outcome: outcomeOf(outcome) });
    stopped.resolve();
    input.destroy();
    if (!started) {
      Promise.resolve(output.flush()).finally(() => {
        settle();
        if (outputBroken) forceExit(1);
      });
    }
  }

  function failFatal(code, error) {
    const message = errorMessage(error, code);
    logError(message);
    setExitCode(1);
    finish({ kind: 'failed', code, message });
  }

  const safeSetTimer = (fn, ms) => baseSetTimer(() => {
    if (ending) return;
    try {
      const pending = fn();
      if (pending && typeof pending.then === 'function') {
        pending.catch(error => {
          if (!ending) failFatal('callback_failed', error);
        });
      }
    } catch (error) {
      failFatal('callback_failed', error);
    }
  }, ms);

  /** Viewing is optional: a failure here ends the recording, not the run. */
  function observeSubagents(event) {
    try {
      subagents?.event(event);
    } catch (error) {
      logError(errorMessage(error, 'subagent recording failed'));
      subagents = undefined;
    }
  }

  async function stopJobs(status) {
    jobs?.flushPending();
    for (const job of jobs?.live ?? []) {
      if (!jobs.active.has(job.jobId)) continue;
      if (session.stopTask && job.stoppable) {
        const response = await session.stopTask(job.jobId);
        if (!jobs.active.has(job.jobId)) continue;
        if (response.kind !== 'accepted') throw new Error('native task stop was not accepted');
      }
      jobs.update(job.jobId, { status }, false);
    }
  }

  const context = () => ({ session, ended: ending, convergence, steps, jobs, approvals, finish, stopJobs });

  async function run(command) {
    const { plan, id } = command;
    sensitive.push(...Object.values(command.sessionEnv ?? {}));
    epoch = command.streamEpoch;
    try {
      let fresh = !plan.nativeSessionId;
      try {
        session = await open(plan, undefined, command.sessionEnv);
        if (plan.nativeSessionId && session.id !== plan.nativeSessionId) throw new Error('runtime did not reopen requested session');
      } catch (error) {
        if (command.type !== 'start' || !plan.nativeSessionId || typeof plan.freshSessionPrefix !== 'string') throw error;
        await session?.dispose();
        session = await open({ ...plan, nativeSessionId: undefined }, undefined, command.sessionEnv);
        fresh = true;
      }
      if (ending) return;
      emit('session', { nativeSessionId: session.id, capabilities: { answer: typeof session.answerQuestion === 'function', approve: typeof session.answerApproval === 'function', steer: typeof session.steer === 'function' && command.type === 'start', stopJob: typeof session.stopTask === 'function' } });
      if (ending) return;
      // A prompt request is speculative until OAR accepts it or native execution starts.
      const startingPrompts = new Set();
      const rootStarted = () => {
        startingPrompts.clear();
        children?.rootStarted();
        convergence.start();
      };
      steps = new Steps(emit, plan.runtime, { ...options, setTimer: safeSetTimer, onStart: rootStarted });
      jobs = new Jobs(emit, { ...options, setTimer: safeSetTimer, stoppable: typeof session.stopTask === 'function', onReceipt: () => { convergence.receiptPending = true; }, onChange: () => convergence.check() });
      approvals = new Approvals({ session, runtime: plan.runtime, emit: (type, fields) => { steps.flush(); emit(type, fields); }, onChange: () => convergence.touch() });
      convergence = new Convergence({ emit, steps, jobs, approvals, finish, stopJobs, ...options, setTimer: safeSetTimer });
      children = plan.runtime === 'codex' ? new CodexChildren({ rootId: session.id, jobs, onTitle: (id, title) => subagents?.describe(id, title), ...options, setTimer: safeSetTimer }) : undefined;
      subagents = new Subagents({ rootId: session.id, runtime: plan.runtime, emit, setTimer: safeSetTimer, ...(options.clearTimer ? { clearTimer: options.clearTimer } : {}) });
      const metrics = new Metrics(steps, session, plan.runtime, !fresh);
      const afterSeq = session.records().at(-1)?.seq ?? -1;
      unsubscribe = session.rawEvents(record => {
        if (ending) return;
        try {
          convergence.touch();
          if (record.seq > afterSeq && record.sessionId === session.id && !record.agentPath?.length) {
            if (record.kind === 'request' && record.direction === 'toRuntime' && record.body.kind === 'prompt') {
              startingPrompts.add(record.id);
            } else if (record.kind === 'response' && startingPrompts.delete(record.requestId) && record.body.kind === 'accepted') {
              rootStarted();
            }
          }
          if (record.kind === 'frame') {
            const native = record.body.native;
            if (record.sessionId === session.id && !record.agentPath?.length) metrics.native(native);
            jobs.native(native);
            children?.native(record.body.type, native);
            if (native?.type === 'turn_end' && record.sessionId === session.id && !record.agentPath?.length) steps.boundary();
          }
          if (record.kind === 'request' && record.direction === 'toApp' && record.body.kind === 'native') {
            jobs.snapshot(record.body.native);
            const question = userQuestionOf(record.body.type, record.body.native);
            if (approvals.request(record)) return;
            if (question && session.answerQuestion) { steps.flush(); emit('question', { requestId: record.id, question }); }
          }
        } catch (error) {
          failFatal('observer_failed', error);
        }
      }, { sessionId: session.id, afterSeq: -1 });
      if (ending) return;
      unsubscribeEvents = session.events(event => {
        if (ending) return;
        try {
          metrics.event(event);
          jobs.event(event);
          children?.event(event);
          approvals.event(event);
          observeSubagents(event);
          if (event.sessionId !== session.id || event.agentPath?.length) return;
          steps.inputEvidence(event);
          if (event.kind === 'exited') { finish({ kind: 'failed', code: 'runtime_exited', message: event.reason }); return; }
          if (event.kind === 'turn_active') rootStarted();
          else if (event.kind === 'turn_ended' && command.type !== 'compact') {
            startingPrompts.clear();
            children?.rootEnded();
            convergence.end(outcomeOf(event.outcome));
          }
          else steps.event(event);
        } catch (error) {
          failFatal('observer_failed', error);
        }
      }, { cursor: { sessionId: session.id, afterSeq: -1 } });
      if (ending) return;
      if (command.type === 'compact') {
        if (!session.compact) throw new Error('runtime does not support manual compaction');
        const compacted = await session.compact();
        if (ending) return;
        if (compacted?.kind === 'completed' && !steps.compactions) {
          steps.close(false);
          emit('compaction', { trigger: 'manual' });
        }
        finish(outcomeOf(compacted));
      } else {
        const inputId = randomUUID();
        const inputText = fresh && plan.freshSessionPrefix ? `${plan.freshSessionPrefix}\n\n${plan.input}` : plan.input;
        const admission = await session.prompt(inputText, { inputId });
        if (ending) return;
        result(id, { kind: admission.kind, code: admission.code, reason: admission.reason });
        if (admission.kind !== 'accepted') finish({ kind: 'failed', code: admission.code, message: admission.reason });
        else {
          void awaitTurnEnd(session, afterSeq, inputId).then(outcome => {
            if (!ending && convergence.running && ['handled', 'failed', 'aborted'].includes(outcome.kind)) { children?.rootEnded(); convergence.end(outcomeOf(outcome)); }
          }).catch(error => {
            if (!ending) failFatal('observer_failed', error);
          });
          await stopped.promise;
        }
      }
    } catch (error) {
      // 会话未打开时没有 session 帧，ended 就是首帧；用独立错误码区分启动失败与运行中失败。
      if (seq === 0) logError(`native session did not open: ${errorMessage(error, 'unknown error')}`);
      finish({ kind: 'failed', code: seq === 0 ? 'session_open_failed' : 'operation_failed', message: errorMessage(error, 'operation failed') });
    } finally {
      detachObservers();
      await Promise.allSettled(controls);
      try { await session?.dispose(); } catch { logError('OAR session disposal failed'); setExitCode(1); }
      await output.flush();
      settle();
      if (outputBroken) forceExit(1);
    }
  }

  function handleLine(line) {
    if (ending) return;
    let command;
    try {
      command = JSON.parse(line);
      if (!Number.isSafeInteger(command?.id) || command.id < 1) throw new Error('invalid command');
      if (!started) {
        if (!['start', 'compact'].includes(command.type) || !command.plan || !command.streamEpoch) throw new Error('expected start or compact with plan');
        const { runId } = command.plan;
        if (typeof runId !== 'string' || !/^[1-9]/.test(runId) || /[^0-9]/.test(runId) ||
            runId.length > 19 || BigInt(runId) > 9223372036854775807n) throw new Error('invalid runId');
      }
      if (commands.has(command.id)) { finish({ kind: 'failed', code: 'duplicate_command_id' }); return; }
      commands.add(command.id);
    } catch (error) { finish({ kind: 'failed', code: 'invalid_command', message: errorMessage(error, 'invalid command') }); return; }
    if (!started) { started = true; void run(command); }
    else {
      const pending = control(command, context())
        .then(outcome => { if (!outputBroken) result(command.id, outcome); })
        .catch(error => failFatal('control_failed', error));
      controls.add(pending);
      void pending.finally(() => controls.delete(pending));
    }
  }

  let chunks = [];
  let bufferedBytes = 0;

  input.on('data', raw => {
    if (ending) return;
    const chunk = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
    let offset = 0;
    while (offset < chunk.length && !ending) {
      const nl = chunk.indexOf(0x0a, offset);
      if (nl === -1) {
        const rest = chunk.subarray(offset);
        if (bufferedBytes + rest.length >= maxInputBytes) {
          chunks = [];
          bufferedBytes = 0;
          failFatal('input_too_large', 'bridge stdin line limit exceeded');
          return;
        }
        chunks.push(rest);
        bufferedBytes += rest.length;
        return;
      }
      const piece = chunk.subarray(offset, nl);
      if (bufferedBytes + piece.length >= maxInputBytes) {
        chunks = [];
        bufferedBytes = 0;
        failFatal('input_too_large', 'bridge stdin line limit exceeded');
        return;
      }
      let lineBuf = chunks.length === 0 ? piece : Buffer.concat([...chunks, piece], bufferedBytes + piece.length);
      chunks = [];
      bufferedBytes = 0;
      if (lineBuf.length > 0 && lineBuf[lineBuf.length - 1] === 0x0d) {
        lineBuf = lineBuf.subarray(0, lineBuf.length - 1);
      }
      handleLine(lineBuf.toString('utf8'));
      offset = nl + 1;
    }
  });

  const handleEnd = () => {
    if (ending) return;
    if (bufferedBytes > 0) {
      let lineBuf = chunks.length === 1 ? chunks[0] : Buffer.concat(chunks, bufferedBytes);
      chunks = [];
      bufferedBytes = 0;
      if (lineBuf.length > 0 && lineBuf[lineBuf.length - 1] === 0x0d) {
        lineBuf = lineBuf.subarray(0, lineBuf.length - 1);
      }
      handleLine(lineBuf.toString('utf8'));
    }
    if (!ending) finish({ kind: 'aborted' });
  };
  input.on('end', handleEnd);
  input.on('close', () => { if (!ending) finish({ kind: 'aborted' }); });
  input.on('error', error => { if (!ending) failFatal('input_failed', error); });
}
