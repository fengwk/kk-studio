import { callId, clip } from './frames.mjs';

const statuses = { pending: 'RUNNING', running: 'RUNNING', paused: 'RUNNING', completed: 'COMPLETED', succeeded: 'COMPLETED', failed: 'FAILED', stopped: 'CANCELLED', cancelled: 'CANCELLED', killed: 'CANCELLED', timed_out: 'TIMED_OUT' };
export class Jobs {
  constructor(emit, { stoppable = false, now = Date.now, onReceipt = () => {}, onChange = () => {}, graceMillis = 5000, setTimer = setTimeout, clearTimer = clearTimeout } = {}) {
    Object.assign(this, { emit, stoppable, now, onReceipt, onChange, graceMillis, setTimer, clearTimer });
    this.jobs = new Map();
    this.taskFacts = new Map();
    this.pending = new Map();
  }
  get live() { return [...this.jobs.values()].filter(j => j.status === 'RUNNING' || j.status === 'STOPPING'); }
  clearPending(id) {
    this.clearTimer(this.pending.get(id)?.timer);
    this.pending.delete(id);
  }
  preview(id, fields, wakes = true) {
    if (typeof id !== 'string' || !id || Buffer.byteLength(id) > 256) return;
    if (this.jobs.get(id)?.endedAt) return;
    if (!this.jobs.has(id)) this.jobs.set(id, { jobId: id, kind: 'OTHER', title: id, status: 'RUNNING', startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable });
    const previous = this.pending.get(id);
    const pending = { fields: { ...previous?.fields, ...fields }, wakes };
    pending.timer = previous?.timer ?? this.setTimer(() => this.update(id, { status: 'UNKNOWN' }, false), this.graceMillis);
    this.pending.set(id, pending);
    this.onChange();
  }
  flushPending(onlyId) { for (const id of [...this.pending.keys()]) if (onlyId === undefined || id === onlyId) this.update(id, { status: 'UNKNOWN' }, false); }
  dispose() { for (const id of [...this.pending.keys()]) this.clearPending(id); }
  update(id, fields, wakes = true, { restart = false, native = false } = {}) {
    if (typeof id !== 'string' || !id || Buffer.byteLength(id) > 256) return;
    let previous = this.jobs.get(id);
    if (previous?.endedAt && !restart) return;
    if (restart) this.clearPending(id);
    if (restart && previous?.endedAt) {
      previous = { ...previous, startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable };
      for (const key of ['report', 'error', 'activity', 'turns', 'toolCalls', 'endedAt']) delete previous[key];
    }
    const pending = this.pending.get(id);
    if (pending && fields.status && !['RUNNING', 'STOPPING'].includes(fields.status)) {
      fields = native ? { ...pending.fields, ...fields } : { ...fields, ...pending.fields };
      if (!native) wakes = pending.wakes;
      this.clearPending(id);
    }
    const job = { jobId: id, kind: 'OTHER', status: 'RUNNING', title: id, startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable, ...previous, ...fields };
    if (!['RUNNING', 'STOPPING'].includes(job.status)) {
      job.endedAt ??= new Date(this.now()).toISOString();
      job.stoppable = false;
      if (wakes && ['COMPLETED', 'FAILED', 'TIMED_OUT'].includes(job.status) && (!previous || ['RUNNING', 'STOPPING'].includes(previous.status))) this.onReceipt(id);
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
      title: fact.description || e.taskId, callId: callId(fact.toolCallId), model: fact.model,
    };
    if (e.description && e.kind !== 'task_started') fields.activity = e.description;
    if (e.kind === 'task_started') fields.status = 'RUNNING';
    if (e.status) fields.status = statuses[e.status] ?? 'UNKNOWN';
    if (e.output || e.summary) fields.report = e.output || e.summary;
    if (e.error) fields.error = e.error;
    const restart = e.kind === 'task_started' || e.kind === 'task_updated' && ['pending', 'running', 'paused'].includes(e.status);
    if (e.kind === 'task_updated' && fields.status && !['RUNNING', 'STOPPING'].includes(fields.status)) this.preview(e.taskId, fields);
    else this.update(e.taskId, fields, true, { restart, native: true });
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
      this.update(j.id, { kind: /agent/i.test(j.kind) ? 'SUBAGENT' : 'SHELL', title: j.summary || j.id, callId: callId(n.toolCallId), agent: j.agentType, stoppable: false });
    }
    for (const id of details?.endedJobIds ?? []) this.preview(id, { status: statuses[details.outcomes?.[id]] ?? 'CANCELLED' }, (statuses[details.outcomes?.[id]] ?? 'CANCELLED') !== 'CANCELLED');
    const message = n?.type === 'message_end' ? n.message : n?.type === 'entry_appended' ? n.entry : undefined;
    if (message?.customType === 'pi-base-job-result') {
      for (const j of message.details?.jobs ?? []) this.update(j.id, { status: statuses[j.outcome] ?? 'UNKNOWN', report: j.report, error: j.error }, true, { native: true });
    }
  }
}
