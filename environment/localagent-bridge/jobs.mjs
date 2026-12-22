import { clip } from './frames.mjs';

const statuses = { pending: 'RUNNING', running: 'RUNNING', paused: 'RUNNING', completed: 'COMPLETED', succeeded: 'COMPLETED', failed: 'FAILED', stopped: 'CANCELLED', cancelled: 'CANCELLED', timed_out: 'TIMED_OUT' };
export class Jobs {
  constructor(emit, { stoppable = false, now = Date.now, onReceipt = () => {}, onChange = () => {} } = {}) {
    Object.assign(this, { emit, stoppable, now, onReceipt, onChange });
    this.jobs = new Map();
    this.taskFacts = new Map();
  }
  get live() { return [...this.jobs.values()].filter(j => j.status === 'RUNNING' || j.status === 'STOPPING'); }
  update(id, fields, wakes = true) {
    if (typeof id !== 'string' || !id || Buffer.byteLength(id) > 256) return;
    const previous = this.jobs.get(id);
    const job = { jobId: id, kind: 'OTHER', status: 'RUNNING', title: id, startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable, ...previous, ...fields };
    if (['RUNNING', 'STOPPING'].includes(job.status) && previous?.endedAt) {
      delete job.endedAt;
      job.stoppable = this.stoppable;
    }
    if (!['RUNNING', 'STOPPING'].includes(job.status)) {
      job.endedAt ??= new Date(this.now()).toISOString();
      job.stoppable = false;
      if (wakes && job.status !== 'CANCELLED' && (!previous || ['RUNNING', 'STOPPING'].includes(previous.status))) this.onReceipt(id);
    }
    job.title = [...job.title].slice(0, 200).join('');
    if (job.activity) job.activity = [...job.activity].slice(0, 200).join('');
    if (job.report) job.report = clip(job.report, 16 << 10).text;
    if (job.error) job.error = clip(job.error, 16 << 10).text;
    this.jobs.set(id, job);
    this.emit('job', { job });
    this.onChange();
  }
  event(e) {
    if (!e.kind.startsWith('task_')) return;
    const fact = { ...this.taskFacts.get(e.taskId), ...e };
    this.taskFacts.set(e.taskId, fact);
    if ((!fact.background || fact.ambient) && !this.jobs.has(e.taskId)) return;
    const fields = this.jobs.has(e.taskId) ? {} : {
      kind: /agent/i.test(fact.taskType) ? 'SUBAGENT' : /shell|bash/i.test(fact.taskType) ? 'SHELL' : 'OTHER',
      title: fact.description || e.taskId, callId: fact.toolCallId, model: fact.model,
    };
    if (e.description && e.kind !== 'task_started') fields.activity = e.description;
    if (e.kind === 'task_started') fields.status = 'RUNNING';
    if (e.status) fields.status = statuses[e.status] ?? 'UNKNOWN';
    if (e.output || e.summary) fields.report = e.output || e.summary;
    if (e.error) fields.error = e.error;
    this.update(e.taskId, fields);
  }
  snapshot(n, diagnostic = console.error) {
    if (n?.method !== 'setStatus' || n.statusKey !== 'pi-base:jobs') return;
    let snapshot;
    try {
      if (typeof n.statusText !== 'string' || Buffer.byteLength(n.statusText) > 8192) throw new Error();
      snapshot = JSON.parse(n.statusText);
      if (snapshot?.v !== 1 || !Array.isArray(snapshot.jobs) || !snapshot.jobs.every(j => j && typeof j.id === 'string' && j.id.length && Buffer.byteLength(j.id) <= 256 && ['subagent', 'shell'].includes(j.kind) && j.status === 'running' &&
        ['turns', 'toolCalls'].every(key => j[key] === undefined || Number.isSafeInteger(j[key]) && j[key] >= 0) &&
        ['activity', 'model'].every(key => j[key] === undefined || typeof j[key] === 'string'))) throw new Error();
    } catch {
      if (!this.snapshotDiagnostic) { this.snapshotDiagnostic = true; diagnostic('Invalid pi-base:jobs activity snapshot ignored'); }
      return;
    }
    for (const j of snapshot.jobs) {
      if (this.jobs.has(j.id) && !this.live.some(job => job.jobId === j.id)) continue;
      const fields = { kind: j.kind === 'subagent' ? 'SUBAGENT' : 'SHELL', stoppable: false };
      for (const key of ['turns', 'toolCalls', 'activity', 'model']) if (j[key] !== undefined) fields[key] = j[key];
      this.update(j.id, fields);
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
