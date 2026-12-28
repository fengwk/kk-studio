import { boundedTitle, callId, clip } from './frames.mjs';

const terminalStates = { completed: 'COMPLETED', errored: 'FAILED', interrupted: 'CANCELLED', shutdown: 'CANCELLED', notFound: 'UNKNOWN' };
const terminalOutcomes = { completed: 'COMPLETED', aborted: 'CANCELLED', failed: 'FAILED' };
const reportBytes = 16 << 10;

/**
 * Codex's `multi_agent` collaboration reports child threads as linked sessions, without task events.
 * A child still running when the root turn ends becomes a job, so the bridge keeps the process alive;
 * a child the root turn waited for stays part of that tool call and adds no job.
 * `multi_agent_v2` children have task events with the thread as task id and belong to Jobs alone.
 */
export class CodexChildren {
  constructor({ rootId, jobs, onTitle = () => {}, graceMillis = 5000, setTimer = setTimeout, clearTimer = clearTimeout }) {
    Object.assign(this, { rootId, jobs, onTitle, graceMillis, setTimer, clearTimer });
    this.children = new Map();
    this.tasks = new Set();
    this.rootActive = true;
  }

  child(id) {
    let child = this.children.get(id);
    if (!child) this.children.set(id, child = { status: 'LINKED', text: '', promoted: false });
    return child;
  }

  event(e) {
    if (e.kind.startsWith('task_')) {
      this.tasks.add(e.taskId);
      this.drop(e.taskId);
      return;
    }
    if (e.kind === 'session_linked') {
      if (e.child === this.rootId || this.tasks.has(e.child)) return;
      this.await(e.child, this.child(e.child));
      return;
    }
    if (e.sessionId === this.rootId) {
      if (e.kind === 'turn_active' || e.kind === 'turn_started') this.rootActive = true;
      return;
    }
    if (this.tasks.has(e.sessionId)) return;
    if (e.kind === 'turn_active') this.start(e.sessionId);
    else if (e.kind === 'turn_ended') this.end(e.sessionId, terminalOutcomes[e.outcome?.kind] ?? 'UNKNOWN', e.outcome?.message ?? e.outcome?.reason);
    else if (e.kind === 'tool_call_started' && this.children.has(e.sessionId)) this.child(e.sessionId).text = '';
    else if (e.kind === 'text_delta' && this.children.has(e.sessionId)) {
      const child = this.child(e.sessionId);
      if (child.text.length < reportBytes) child.text += e.text;
    }
  }

  /** Collaboration items name the child, its prompt, and the final state seen by `wait` or `closeAgent`. */
  native(method, params) {
    const item = method === 'item/completed' || method === 'item/started' ? params?.item : undefined;
    if (item?.type !== 'collabAgentToolCall') return;
    if (item.tool === 'spawnAgent') {
      for (const id of Array.isArray(item.receiverThreadIds) ? item.receiverThreadIds : []) {
        if (typeof id !== 'string' || id === this.rootId || this.tasks.has(id)) continue;
        const child = this.child(id);
        child.callId ??= callId(item.id);
        if (typeof item.prompt === 'string' && !child.title) {
          child.title = boundedTitle(item.prompt);
          this.onTitle(id, child.title);
        }
      }
    }
    for (const [id, state] of Object.entries(item.agentsStates ?? {})) {
      const status = terminalStates[state?.status];
      if (status && this.children.has(id)) this.end(id, status, status === 'FAILED' ? state.message : undefined);
    }
  }

  /** A link can precede the child's first turn; one that never starts must not hold the process. */
  await(id, child) {
    if (child.status !== 'LINKED' || child.timer !== undefined) return;
    child.timer = this.setTimer(() => { if (child.status === 'LINKED') this.end(id, 'UNKNOWN'); }, this.graceMillis);
  }

  start(id) {
    const child = this.child(id);
    this.clearTimer(child.timer);
    child.timer = undefined;
    const restart = child.promoted && child.status !== 'RUNNING';
    Object.assign(child, { status: 'RUNNING', text: '' });
    if (restart || !this.rootActive) this.promote(id, child, restart);
  }

  end(id, status, error) {
    const child = this.children.get(id);
    if (!child || child.status !== 'RUNNING' && child.status !== 'LINKED') return;
    this.clearTimer(child.timer);
    child.timer = undefined;
    child.status = status;
    if (!child.promoted) return;
    this.jobs.update(id, { status, ...(status === 'COMPLETED' && child.text ? { report: clip(child.text, reportBytes).text } : {}),
      ...(status === 'FAILED' && typeof error === 'string' ? { error } : {}) });
  }

  promote(id, child, restart = false) {
    child.promoted = true;
    this.jobs.update(id, { kind: 'SUBAGENT', status: 'RUNNING', title: child.title || id, callId: child.callId, stoppable: false }, true, { restart });
  }

  rootEnded() {
    this.rootActive = false;
    for (const [id, child] of this.children) {
      if (!child.promoted && (child.status === 'RUNNING' || child.status === 'LINKED')) this.promote(id, child);
    }
  }

  drop(id) {
    this.clearTimer(this.children.get(id)?.timer);
    this.children.delete(id);
  }

  dispose() {
    for (const id of [...this.children.keys()]) this.drop(id);
  }
}
