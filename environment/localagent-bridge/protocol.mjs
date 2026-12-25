import { randomUUID } from 'node:crypto';
import { createInterface } from 'node:readline';
import { awaitTurnEnd, userQuestionOf } from '@botiverse/oar/observe';
import { frameWriter } from './output.mjs';
import { Steps } from './steps.mjs';
import { Jobs } from './jobs.mjs';
import { Convergence } from './convergence.mjs';
import { control } from './controls.mjs';
import { Metrics, outcomeOf } from './frames.mjs';

export function encodeFrame(frame, handle) {
  return JSON.stringify(frame, (_, value) => value === null ? undefined : handle && typeof value === 'string' ? value.replaceAll(handle, '[redacted]') : value);
}

export function serve(open, options = {}) {
  const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
  const stopped = Promise.withResolvers();
  const commands = new Set(), controls = new Set();
  let session, steps, jobs, convergence, epoch, started = false, ending = false, seq = 0, outputBroken = false;
  const handle = process.env.KK_EXECUTION_HANDLE;
  const output = frameWriter(process.stdout, error => { outputBroken = true; console.error(error.message); process.exitCode = 1; finish({ kind: 'failed', code: 'output_failed' }); });
  const write = frame => output.write(`${encodeFrame(frame, handle)}\n`);
  const emit = (type, fields = {}) => write({ type, streamEpoch: epoch, seq: ++seq, ...fields });
  const result = (id, outcome) => write({ type: 'result', id, outcome });
  function finish(outcome) {
    if (ending) return;
    ending = true;
    convergence?.dispose();
    jobs?.flushPending();
    jobs?.dispose();
    for (const job of jobs?.live ?? []) jobs.update(job.jobId, { status: outcome?.kind === 'aborted' ? 'CANCELLED' : 'UNKNOWN' }, false);
    steps?.close(false);
    emit('ended', { outcome: outcomeOf(outcome) });
    stopped.resolve();
    lines.close();
    process.stdin.destroy();
  }
  async function stopJobs(status) {
    jobs?.flushPending();
    for (const job of jobs?.live ?? []) {
      if (session.stopTask && job.stoppable) await session.stopTask(job.jobId);
      jobs.update(job.jobId, { status }, false);
    }
  }
  const context = () => ({ session, ended: ending, convergence, steps, jobs, finish, stopJobs });
  async function run(command) {
    const { plan, id } = command;
    epoch = command.streamEpoch;
    let unsubscribe, unsubscribeEvents;
    try {
      let fresh = !plan.nativeSessionId;
      try {
        session = await open(plan);
        if (plan.nativeSessionId && session.id !== plan.nativeSessionId) throw new Error('runtime did not reopen requested session');
      } catch (error) {
        if (command.type !== 'start' || !plan.nativeSessionId || typeof plan.freshSessionPrefix !== 'string') throw error;
        await session?.dispose();
        session = await open({ ...plan, nativeSessionId: undefined });
        fresh = true;
      }
      if (ending) return;
      emit('session', { nativeSessionId: session.id, capabilities: { answer: typeof session.answerQuestion === 'function', steer: typeof session.steer === 'function' && command.type === 'start', compact: typeof session.compact === 'function', stopJob: typeof session.stopTask === 'function' } });
      steps = new Steps(emit, plan.runtime, { ...options, onStart: () => convergence.start() });
      jobs = new Jobs(emit, { ...options, stoppable: typeof session.stopTask === 'function', onReceipt: id => convergence.receipts.add(id), onChange: () => convergence.check() });
      convergence = new Convergence({ emit, steps, jobs, finish, stopJobs, ...options });
      const metrics = new Metrics(steps, session, plan.runtime, !fresh);
      const afterSeq = session.records().at(-1)?.seq ?? -1;
      unsubscribe = session.rawEvents(record => {
        if (ending) return;
        convergence.touch();
        if (record.kind === 'frame') {
          const native = record.body.native;
          if (record.sessionId === session.id && !record.agentPath?.length) metrics.native(native);
          jobs.native(native);
          if (native?.type === 'turn_end' && record.sessionId === session.id && !record.agentPath?.length) steps.boundary();
        }
        if (record.kind === 'request' && record.direction === 'toApp' && record.body.kind === 'native') {
          jobs.snapshot(record.body.native);
          const question = userQuestionOf(record.body.type, record.body.native);
          if (question && session.answerQuestion) { steps.flush(); emit('question', { requestId: record.id, question }); }
        }
      }, { sessionId: session.id, afterSeq: -1 });
      unsubscribeEvents = session.events(event => {
        if (ending) return;
        metrics.event(event);
        jobs.event(event);
        if (event.sessionId !== session.id || event.agentPath?.length) return;
        steps.inputEvidence(event);
        if (event.kind === 'exited') { finish({ kind: 'failed', code: 'runtime_exited', message: event.reason }); return; }
        if (['turn_active', 'turn_started'].includes(event.kind)) convergence.start();
        else if (event.kind === 'turn_ended' && command.type !== 'compact') convergence.end(outcomeOf(event.outcome));
        else steps.event(event);
      }, { cursor: { sessionId: session.id, afterSeq: -1 } });
      if (command.type === 'compact') {
        if (!session.compact) throw new Error('runtime does not support manual compaction');
        const compacted = await session.compact();
        if (!steps.compactions) emit('compaction', { trigger: 'manual' });
        finish(outcomeOf(compacted));
      } else {
        const inputId = randomUUID();
        const input = fresh && plan.freshSessionPrefix ? `${plan.freshSessionPrefix}\n\n${plan.input}` : plan.input;
        const admission = await session.prompt(input, { inputId });
        result(id, { kind: admission.kind, code: admission.code, reason: admission.reason });
        if (admission.kind !== 'accepted') finish({ kind: 'failed', code: admission.code, message: admission.reason });
        else {
          void awaitTurnEnd(session, afterSeq, inputId).then(outcome => {
            if (!ending && convergence.running && ['handled', 'failed', 'aborted'].includes(outcome.kind)) convergence.end(outcomeOf(outcome));
          }).catch(error => finish({ kind: 'failed', message: error.message }));
          await stopped.promise;
        }
      }
    } catch (error) {
      // 会话未打开时没有 session 帧，ended 就是首帧；用独立错误码区分启动失败与运行中失败。
      if (seq === 0) console.error(`native session did not open: ${error.message}`);
      finish({ kind: 'failed', code: seq === 0 ? 'session_open_failed' : 'operation_failed', message: error.message });
    } finally {
      unsubscribe?.(); unsubscribeEvents?.();
      await Promise.allSettled(controls);
      try { await session?.dispose(); } catch { console.error('OAR session disposal failed'); process.exitCode = 1; }
      await output.flush();
      if (outputBroken) process.exit(1);
    }
  }
  lines.on('close', () => { if (!ending) finish({ kind: 'aborted' }); });
  lines.on('line', line => {
    if (ending) return;
    let command;
    try {
      command = JSON.parse(line);
      if (!Number.isSafeInteger(command?.id) || command.id < 1) throw new Error('invalid command');
      if (!started && (!['start', 'compact'].includes(command.type) || !command.plan || !command.streamEpoch)) throw new Error('expected start or compact with plan');
      if (commands.has(command.id)) { finish({ kind: 'failed', code: 'duplicate_command_id' }); return; }
      commands.add(command.id);
    } catch (error) { finish({ kind: 'failed', code: 'invalid_command', message: error.message }); return; }
    if (!started) { started = true; void run(command); }
    else {
      const pending = control(command, context()).then(outcome => result(command.id, outcome));
      controls.add(pending);
      void pending.finally(() => controls.delete(pending));
    }
  });
}
