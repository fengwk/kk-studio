const statuses = { pending: 'RUNNING', running: 'RUNNING', paused: 'RUNNING', completed: 'COMPLETED', succeeded: 'COMPLETED', failed: 'FAILED', stopped: 'CANCELLED', cancelled: 'CANCELLED', timed_out: 'TIMED_OUT' };
export class Jobs {
  constructor(emit, { stoppable = false, now = Date.now, onReceipt = () => {}, onChange = () => {} } = {}) {
    Object.assign(this, { emit, stoppable, now, onReceipt, onChange });
    this.jobs = new Map();
  }
  get live() { return [...this.jobs.values()].filter(j => j.status === 'RUNNING' || j.status === 'STOPPING'); }
  update(id, fields, wakes = true) {
    if (typeof id !== 'string' || !id || Buffer.byteLength(id) > 256) return;
    const previous = this.jobs.get(id);
    const job = { jobId: id, kind: 'OTHER', status: 'RUNNING', title: id, startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable, ...previous, ...fields };
    if (!['RUNNING', 'STOPPING'].includes(job.status)) {
      job.endedAt ??= new Date(this.now()).toISOString();
      job.stoppable = false;
      if (wakes && job.status !== 'CANCELLED' && (!previous || ['RUNNING', 'STOPPING'].includes(previous.status))) this.onReceipt(id);
    }
    this.jobs.set(id, job);
    this.emit('job', { job });
    this.onChange();
  }
  event(e) {
    if (!e.kind.startsWith('task_')) return;
    if (e.kind === 'task_started') {
      if (!e.background || e.ambient) return;
      this.update(e.taskId, { kind: /agent/i.test(e.taskType) ? 'SUBAGENT' : /shell|bash/i.test(e.taskType) ? 'SHELL' : 'OTHER', title: e.description || e.taskId, callId: e.toolCallId });
    } else if (this.jobs.has(e.taskId)) {
      const fields = {};
      if (e.description) fields.activity = e.description;
      if (e.kind === 'task_ended') fields.status = statuses[e.status] ?? 'UNKNOWN';
      if (e.summary) fields.report = e.summary;
      this.update(e.taskId, fields);
    }
  }
  native(n) {
    const details = n?.type === 'tool_execution_end' ? n.result?.details : undefined;
    if (details?.job?.id && details.job.kind !== 'detached') {
      const j = details.job;
      this.update(j.id, { kind: /agent/i.test(j.kind) ? 'SUBAGENT' : 'SHELL', title: j.summary || j.id, callId: n.toolCallId, agent: j.agentType, stoppable: false });
    }
    for (const id of details?.endedJobIds ?? []) this.update(id, { status: statuses[details.outcomes?.[id]] ?? 'CANCELLED' }, false);
    const message = n?.type === 'message_end' ? n.message : n?.type === 'entry_appended' ? n.entry : undefined;
    if (message?.customType === 'pi-base-job-result') {
      for (const j of message.details?.jobs ?? []) this.update(j.id, { status: statuses[j.outcome] ?? 'UNKNOWN', report: j.report, error: j.error }, !message.details?.cause);
    }
  }
}
