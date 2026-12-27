import { boundedTitle, callId, clip } from './frames.mjs';

const statuses = { pending: 'RUNNING', running: 'RUNNING', paused: 'RUNNING', completed: 'COMPLETED', succeeded: 'COMPLETED', failed: 'FAILED', stopped: 'CANCELLED', cancelled: 'CANCELLED', killed: 'CANCELLED', timed_out: 'TIMED_OUT' };
const active = status => status === 'RUNNING' || status === 'STOPPING';
const validId = id => typeof id === 'string' && id && Buffer.byteLength(id) <= 256;
const recentLimit = 1024;
const identityLimit = 65536;

function bound(fields) {
  if (fields.title) fields.title = boundedTitle(fields.title);
  if (fields.activity) fields.activity = boundedTitle(fields.activity);
  if (fields.model) fields.model = clip(fields.model, 8192).text;
  if (fields.report) fields.report = clip(fields.report, 16 << 10).text;
  if (fields.error) fields.error = clip(fields.error, 16 << 10).text;
  return fields;
}

export class Jobs {
  constructor(emit, { stoppable = false, now = Date.now, onReceipt = () => {}, onChange = () => {}, graceMillis = 5000, setTimer = setTimeout, clearTimer = clearTimeout } = {}) {
    Object.assign(this, { emit, stoppable, now, onReceipt, onChange, graceMillis, setTimer, clearTimer });
    this.active = new Map();
    this.order = new Map();
    this.nextOrder = 0;
    this.terminal = new Map();
    this.foreground = new Map();
    this.expired = new Map();
    this.pending = new Map();
  }
  // Finalization and stop commands follow first appearance, including after restart.
  get live() { return [...this.active.values()].sort((a, b) => this.order.get(a.jobId) - this.order.get(b.jobId)); }
  isTerminal(id) { return this.terminal.has(id) || this.expired.get(id) === 'terminal'; }
  // Identity metadata pressure must never abort an otherwise healthy session: deduplicate
  // evicted terminal IDs, drop non-restart updates for evicted foreground facts, and recycle
  // the oldest expiry marker when a fresh identity arrives at the total budget.
  admit(id, restart = false) {
    if (this.disposed || !validId(id)) return false;
    const expiredKind = this.expired.get(id);
    if (expiredKind) {
      if (expiredKind === 'terminal' || !restart) return false;
      this.expired.delete(id);
      return true;
    }
    if (!restart && this.terminal.has(id)) return false;
    if (!this.active.has(id) && !this.foreground.has(id) && !this.terminal.has(id) &&
        this.active.size + this.foreground.size + this.terminal.size + this.expired.size >= identityLimit) {
      const oldestExpired = this.expired.keys().next().value;
      if (oldestExpired === undefined) return false;
      this.expired.delete(oldestExpired);
    }
    return true;
  }
  remember(map, id, metadata) {
    map.delete(id);
    map.set(id, metadata);
    if (map.size > recentLimit) {
      const oldest = map.keys().next().value;
      map.delete(oldest);
      this.order.delete(oldest);
      this.expired.delete(oldest);
      this.expired.set(oldest, map === this.terminal ? 'terminal' : 'foreground');
      if (this.expired.size > identityLimit) this.expired.delete(this.expired.keys().next().value);
    }
  }
  clearPending(id) {
    this.clearTimer(this.pending.get(id)?.timer);
    this.pending.delete(id);
  }
  preview(id, fields, wakes = true) {
    if (!this.admit(id)) return;
    this.foreground.delete(id);
    if (!this.order.has(id)) this.order.set(id, this.nextOrder++);
    if (!this.active.has(id)) this.active.set(id, { jobId: id, kind: 'OTHER', title: id, status: 'RUNNING', startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable });
    const previous = this.pending.get(id);
    const pending = { fields: bound({ ...previous?.fields, ...fields }), wakes };
    pending.timer = previous?.timer ?? this.setTimer(() => this.update(id, { status: 'UNKNOWN' }, false), this.graceMillis);
    this.pending.set(id, pending);
    this.onChange();
  }
  flushPending(onlyId) {
    const ids = onlyId === undefined ? [...this.pending.keys()] : [onlyId];
    for (const id of ids) if (this.pending.has(id)) this.update(id, { status: 'UNKNOWN' }, false);
  }
  dispose() {
    this.disposed = true;
    for (const id of this.pending.keys()) this.clearPending(id);
    this.active.clear();
    this.order.clear();
    this.foreground.clear();
    this.terminal.clear();
    this.expired.clear();
  }
  update(id, fields, wakes = true, { restart = false, native = false } = {}) {
    if (!this.admit(id, restart)) return;
    const previous = this.active.get(id) ?? this.terminal.get(id);
    if (restart) this.clearPending(id);
    const pending = this.pending.get(id);
    if (pending && fields.status && !active(fields.status)) {
      fields = native ? { ...pending.fields, ...fields } : { ...fields, ...pending.fields };
      if (!native) wakes = pending.wakes;
      this.clearPending(id);
    }
    const job = { jobId: id, kind: 'OTHER', status: 'RUNNING', title: id, startedAt: new Date(this.now()).toISOString(), stoppable: this.stoppable, ...previous, ...fields };
    bound(job);
    job.title ||= id;
    this.foreground.delete(id);
    if (!this.order.has(id)) this.order.set(id, this.nextOrder++);
    if (active(job.status)) {
      this.terminal.delete(id);
      this.active.set(id, job);
    } else {
      job.stoppable = false;
      this.active.delete(id);
      const { kind, title, callId, model, status } = job;
      this.remember(this.terminal, id, { kind, title, callId, model, status });
      if (wakes && ['COMPLETED', 'FAILED', 'TIMED_OUT'].includes(job.status) && (!previous || active(previous.status))) this.onReceipt(id);
    }
    this.emit('job', { job });
    this.onChange();
  }
  event(e) {
    if (!e.kind.startsWith('task_')) return;
    const restart = e.kind === 'task_started' || e.kind === 'task_updated' && ['pending', 'running', 'paused'].includes(e.status);
    const id = e.taskId;
    if (!this.admit(id, restart)) return;
    const fields = {};
    if (!this.active.has(id) && !this.terminal.has(id)) {
      const fact = this.foreground.get(id) ?? {};
      if (e.taskType !== undefined) fact.kind = /agent/i.test(e.taskType) ? 'SUBAGENT' : /shell|bash/i.test(e.taskType) ? 'SHELL' : 'OTHER';
      if (e.description !== undefined) fact.title = boundedTitle(e.description);
      if (e.toolCallId !== undefined) fact.callId = callId(e.toolCallId);
      if (e.model !== undefined) fact.model = clip(e.model, 8192).text;
      if (e.background !== undefined) fact.background = e.background;
      if (e.ambient !== undefined) fact.ambient = e.ambient;
      if (!fact.background || fact.ambient) {
        this.remember(this.foreground, id, fact);
        return;
      }
      Object.assign(fields, { kind: fact.kind ?? 'OTHER', title: fact.title || id, callId: fact.callId, model: fact.model });
    }
    if (e.description && e.kind !== 'task_started') fields.activity = e.description;
    if (e.kind === 'task_started') fields.status = 'RUNNING';
    if (e.status) fields.status = statuses[e.status] ?? 'UNKNOWN';
    if (e.output || e.summary) fields.report = e.output || e.summary;
    if (e.error) fields.error = e.error;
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
      const fields = { kind: j.kind === 'subagent' ? 'SUBAGENT' : 'SHELL', stoppable: false };
      for (const key of ['turns', 'toolCalls', 'activity', 'model']) if (j[key] !== undefined) fields[key] = j[key];
      this.update(j.id, fields);
    }
  }
  native(n) {
    const details = n?.type === 'tool_execution_end' ? n.result?.details : undefined;
    if (details?.job?.id && details.job.kind !== 'detached') {
      const j = details.job;
      this.update(j.id, { kind: /agent/i.test(j.kind) ? 'SUBAGENT' : 'SHELL', title: j.summary || j.id, callId: callId(n.toolCallId), stoppable: false });
    }
    for (const id of details?.endedJobIds ?? []) this.preview(id, { status: statuses[details.outcomes?.[id]] ?? 'CANCELLED' }, (statuses[details.outcomes?.[id]] ?? 'CANCELLED') !== 'CANCELLED');
    const message = n?.type === 'message_end' ? n.message : n?.type === 'entry_appended' ? n.entry : undefined;
    if (message?.customType === 'pi-base-job-result') {
      for (const j of message.details?.jobs ?? []) this.update(j.id, { status: statuses[j.outcome] ?? 'UNKNOWN', report: j.report, error: j.error }, true, { native: true });
    }
  }
}
