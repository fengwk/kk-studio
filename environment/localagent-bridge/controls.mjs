import { randomUUID } from 'node:crypto';

export async function control(command, { session, ended, convergence, steps, jobs, approvals, finish, stopJobs }) {
  if (ended || !session) return { kind: 'rejected', code: 'not_active' };
  const unsupported = { kind: 'rejected', code: 'unsupported' };
  let deliveryId;
  try {
    let response;
    if (command.type === 'abort') {
      if (convergence.stopping) return { kind: 'rejected', code: 'busy' };
      convergence.stopping = true;
      convergence.touch();
      try {
        await stopJobs('CANCELLED');
        if (convergence.disposed) return { kind: 'rejected', code: 'not_active' };
        if (convergence.running) response = await session.abort();
        if (!response || response.kind === 'rejected' && response.code === 'no_active_turn' && !convergence.running && !convergence.disposed) {
          finish({ kind: 'aborted' });
          response = { kind: 'accepted' };
        }
      } finally {
        convergence.stopping = false;
        convergence.check();
        convergence.touch();
      }
    } else if (command.type === 'stop_job') {
      jobs.flushPending(command.jobId);
      if (!session.stopTask) return unsupported;
      if (jobs.disposed || jobs.isTerminal(command.jobId)) return { kind: 'accepted' };
      const job = jobs.active.get(command.jobId);
      if (job?.stoppable === false) return unsupported;
      response = await session.stopTask(command.jobId);
      if (response.kind === 'accepted' && job) jobs.update(job.jobId, { status: 'CANCELLED' }, false);
    } else if (command.type === 'answer' && session.answerQuestion) {
      response = await session.answerQuestion(command.requestId, command.answer);
    } else if (command.type === 'approve' && session.answerApproval) {
      response = await approvals.decide(command);
    } else if (command.type === 'steer' && session.deliver) {
      if (typeof command.requestId !== 'string' || !command.requestId || typeof command.input !== 'string') return { kind: 'rejected', code: 'invalid_input' };
      const inputId = randomUUID();
      const pending = { requestId: command.requestId, accepted: false, received: false };
      deliveryId = inputId;
      steps.deliveries.add(inputId);
      steps.inputs.set(inputId, pending);
      convergence.check();
      response = await session.deliver(command.input, { when: 'now', inputId });
      if (response.landed === 'rejected' || response.result?.kind === 'rejected') steps.inputs.delete(inputId);
      else { pending.received = true; pending.queued = response.landed === 'queued'; pending.accepted ||= !pending.queued; }
      response = response.result ?? { kind: response.landed === 'rejected' ? 'rejected' : 'accepted', code: response.code, reason: response.reason };
    } else return unsupported;
    return { kind: response.kind, code: response.code, reason: response.reason };
  } catch {
    return { kind: 'unknown', code: 'operation_failed' };
  } finally {
    if (deliveryId) { steps.deliveries.delete(deliveryId); convergence.check(); }
  }
}
