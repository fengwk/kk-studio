import { boundedTitle, callId, clip, toolFrame } from './frames.mjs';

const terminalOutcomes = { completed: 'COMPLETED', aborted: 'CANCELLED', stopped: 'CANCELLED', failed: 'FAILED' };
const chunkBytes = 8 << 10;
const agentBytes = 1 << 20;
const runBytes = 4 << 20;
const agentLimit = 64;
const flushMillis = 500;
const itemKinds = { text_delta: 'text', reasoning: 'thinking' };

/**
 * What native subagents say and do, for viewing only: nothing here decides whether work is running.
 * A subagent is a child session or an agent path inside one, and is announced with its first content.
 * Limits stop its content but never its status.
 */
export class Subagents {
  constructor({ rootId, runtime, emit, setTimer = setTimeout, clearTimer = clearTimeout }) {
    Object.assign(this, { rootId, runtime, emit, setTimer, clearTimer });
    this.agents = new Map();
    this.tasks = new Map();
    this.announced = 0;
    this.bytes = 0;
  }

  id(sessionId, path = []) {
    const parts = [...(sessionId === this.rootId ? [] : [sessionId]), ...path];
    return parts.length ? callId(parts.join('/')) : undefined;
  }

  agent(sessionId, path = []) {
    const id = this.id(sessionId, path);
    let agent = this.agents.get(id);
    if (!agent) {
      agent = { subagentId: id, status: 'RUNNING', items: 0, bytes: 0, tools: new Map() };
      // An agent path ends with the call that started it; a session learns its call from the link.
      if (path.length) Object.assign(agent, { parentId: this.id(sessionId, path.slice(0, -1)), callId: callId(path.at(-1)) });
      this.agents.set(id, agent);
    }
    return agent;
  }

  event(e) {
    if (e.kind.startsWith('task_')) return this.task(e);
    if (e.kind === 'session_linked') {
      if (e.child === this.rootId) return;
      const link = { seq: e.seq, agent: this.agent(e.child) };
      this.change(link.agent, { parentId: this.id(e.parent, e.agentPath), ...(this.call?.seq === e.seq ? { callId: this.call.callId } : {}) });
      this.link = link;
      return;
    }
    if (e.kind.startsWith('tool_call_')) {
      // The link and the call that caused it come from one native frame, in either order.
      this.call = { seq: e.seq, callId: callId(e.callId) };
      if (this.link?.seq === e.seq) this.change(this.link.agent, { callId: this.call.callId });
    }
    if (e.sessionId === this.rootId && !e.agentPath?.length) return;
    if (e.kind === 'turn_active' || e.kind === 'turn_ended') {
      if (!e.agentPath?.length) this.change(this.agent(e.sessionId), { status: e.kind === 'turn_active' ? 'RUNNING' : terminalOutcomes[e.outcome?.kind] ?? 'UNKNOWN' });
    } else if (itemKinds[e.kind]) {
      const text = e.kind === 'reasoning' ? e.content?.kind === 'text' ? e.content.text : undefined : e.text;
      if (text) this.text(this.agent(e.sessionId, e.agentPath), itemKinds[e.kind], text);
    } else if (['tool_call_started', 'tool_call_input', 'tool_call_ended'].includes(e.kind)) this.tool(this.agent(e.sessionId, e.agentPath), e);
  }

  task(e) {
    if (e.childAgentPath?.length) this.tasks.set(e.taskId, this.agent(e.sessionId, e.childAgentPath));
    else if (e.childSessionId && e.childSessionId !== this.rootId) this.tasks.set(e.taskId, this.agent(e.childSessionId));
    const agent = this.tasks.get(e.taskId);
    if (!agent) return;
    const status = e.kind === 'task_started' ? 'RUNNING' : e.status && (terminalOutcomes[e.status] ?? 'RUNNING');
    this.change(agent, { ...(e.toolCallId ? { callId: callId(e.toolCallId) } : {}),
      ...(e.description && e.kind === 'task_started' ? { title: boundedTitle(e.description) } : {}), ...(status ? { status } : {}) });
  }

  /** A title that arrives outside events; the subagent may still have no content. */
  describe(sessionId, title) {
    this.change(this.agent(sessionId), { title });
  }

  change(agent, fields) {
    const changed = Object.entries(fields).some(([key, value]) => agent[key] !== value);
    Object.assign(agent, fields);
    if (changed && agent.announced) { this.flush(agent); this.announce(agent); }
  }

  announce(agent) {
    const { subagentId, parentId, callId, title, status, truncated } = agent;
    if (!agent.announced) this.announced++;
    agent.announced = true;
    this.emit('subagent', { subagentId, parentId, callId, title: title || undefined, status, truncated });
  }

  /** Whether the content still fits; the first refusal marks the subagent incomplete. */
  reserve(agent, bytes) {
    if (agent.truncated) return false;
    if (!agent.announced && this.announced >= agentLimit) return false;
    if (agent.bytes + bytes > agentBytes || this.bytes + bytes > runBytes) {
      agent.truncated = true;
      this.announce(agent);
      return false;
    }
    if (!agent.announced) this.announce(agent);
    agent.bytes += bytes;
    this.bytes += bytes;
    return true;
  }

  text(agent, kind, text) {
    if (agent.pending && agent.pending.kind !== kind) this.flush(agent);
    agent.pending ??= { kind, text: '' };
    agent.pending.text += text;
    if (Buffer.byteLength(agent.pending.text) >= chunkBytes) this.flush(agent);
    else agent.timer ??= this.setTimer(() => this.flush(agent), flushMillis);
  }

  flush(agent) {
    this.clearTimer(agent.timer);
    agent.timer = undefined;
    if (!agent.pending) return;
    const { kind, text } = agent.pending;
    agent.pending = undefined;
    let part = '', size = 0;
    const send = () => { if (part && this.reserve(agent, size)) this.item(agent, agent.items++, { kind, text: part }); part = ''; size = 0; };
    for (const character of text) {
      const bytes = Buffer.byteLength(character);
      if (size + bytes > chunkBytes) send();
      part += character;
      size += bytes;
    }
    send();
  }

  tool(agent, e) {
    this.flush(agent);
    const known = agent.tools.get(e.callId);
    const tool = toolFrame(this.runtime, e, known?.tool);
    if (tool.input !== undefined) {
      const input = clip(tool.input, chunkBytes);
      tool.input = input.text;
      if (input.truncated) tool.inputTruncated = true;
    }
    if (tool.output) {
      const output = clip(tool.output.text, chunkBytes);
      tool.output = { ...tool.output, text: output.text, truncated: tool.output.truncated || output.truncated };
    }
    // The action repeats the input; a large one keeps only what the card title needs.
    if (Buffer.byteLength(JSON.stringify(tool.action)) > chunkBytes) tool.action = { kind: tool.action.kind };
    const size = Buffer.byteLength(JSON.stringify(tool));
    if (!this.reserve(agent, size - (known?.size ?? 0))) return;
    const index = known?.index ?? agent.items++;
    if (tool.state === 'ended') agent.tools.delete(e.callId);
    else agent.tools.set(e.callId, { index, size, tool });
    this.item(agent, index, { kind: 'tool', tool });
  }

  item(agent, index, fields) {
    this.emit('subagent_item', { subagentId: agent.subagentId, index, ...fields });
  }

  finish(aborted) {
    for (const agent of this.agents.values()) {
      this.flush(agent);
      if (agent.status === 'RUNNING') this.change(agent, { status: aborted ? 'CANCELLED' : 'UNKNOWN' });
    }
    this.agents.clear();
  }
}
