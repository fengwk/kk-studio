import { randomUUID } from 'node:crypto';

export async function control(command, { session, ended, convergence, steps, jobs, approvals, finish, stopJobs }) {
  if (ended || !session) return { kind: 'rejected', code: 'not_active' };
  const unsupported = { kind: 'rejected', code: 'unsupported' };
  let deliveryId;
  try {
    let response;
    if (command.type === 'abort') {
      const waiting = convergence.waiting;
      convergence.stopping = true;
      await stopJobs('CANCELLED');
      if (waiting) { finish({ kind: 'aborted' }); response = { kind: 'accepted' }; }
      else { response = await session.abort(); convergence.stopping = false; convergence.check(); }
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
    if (command.type === 'abort') { convergence.stopping = false; convergence.check(); }
    return { kind: 'unknown', code: 'operation_failed' };
  } finally {
    if (deliveryId) { steps.deliveries.delete(deliveryId); convergence.check(); }
  }
}
