export async function control(command, { session, ended, convergence, steps, jobs, finish, stopJobs }) {
  if (ended || !session) return { kind: 'rejected', code: 'not_active' };
  const unsupported = { kind: 'rejected', code: 'unsupported' };
  try {
    let response;
    if (command.type === 'abort') {
      await stopJobs('CANCELLED');
      response = await session.abort();
      if (convergence.waiting) finish({ kind: 'aborted' });
    } else if (command.type === 'stop_job') {
      const job = jobs.jobs.get(command.jobId);
      if (!session.stopTask || job?.stoppable === false) return unsupported;
      response = await session.stopTask(command.jobId);
    } else if (command.type === 'answer' && session.answerQuestion) {
      response = await session.answerQuestion(command.requestId, command.answer);
    } else if (command.type === 'steer' && session.deliver) {
      response = await session.deliver(command.input, { when: 'now' });
      if (response.kind === 'accepted' || response.landed) {
        steps.close(false);
        steps.emit('input', { requestId: command.requestId });
      }
      response = response.result ?? { kind: response.landed ? 'accepted' : response.kind, code: response.code, reason: response.reason };
    } else return unsupported;
    return { kind: response.kind, code: response.code, reason: response.reason };
  } catch {
    return { kind: 'unknown', code: 'operation_failed' };
  }
}
