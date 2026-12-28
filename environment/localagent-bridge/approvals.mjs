import { approvalOf } from '@botiverse/oar/observe';
import { clip, toolFrame } from './frames.mjs';

const reasonBytes = 4 << 10;
const line = value => typeof value === 'string' && value.trim() ? value : undefined;

/**
 * Native permission requests waiting for the host, from the root session or any subagent.
 * Runtimes may reuse a request ID after it settles, so the host only ever sees IDs assigned here:
 * a repeated or late decision then names a settled approval and cannot grant a newer request.
 */
export class Approvals {
  constructor({ session, runtime, emit, onChange = () => {} }) {
    Object.assign(this, { session, runtime, emit, onChange });
    this.pending = new Map();
    this.tools = new Map();
    this.sequence = 0;
  }

  fromSubagent({ sessionId, agentPath }) { return sessionId !== this.session.id || Boolean(agentPath?.length); }

  get size() { return this.pending.size; }

  /** Codex approves an item by ID, so its command or file changes come from the tool call itself. */
  event(e) {
    if (e.kind === 'app_request_cancelled') {
      for (const [id, nativeId] of this.pending) if (nativeId === e.requestId) this.close(id, 'withdrawn');
    } else if (e.kind === 'tool_call_started' || e.kind === 'tool_call_input') {
      this.tools.set(e.callId, { ...this.tools.get(e.callId), subagent: this.fromSubagent(e), ...(e.tool === undefined ? {} : { tool: e.tool }), ...(e.input === undefined ? {} : { input: e.input }) });
    } else if (e.kind === 'tool_call_ended') this.tools.delete(e.callId);
  }

  /** Returns false for a request that is not an approval. */
  request(record) {
    if (typeof this.session.answerApproval !== 'function') return false;
    const prompt = approvalOf(record.body.type, record.body.native);
    if (!prompt) return false;
    const { title, kind, toolCallId, toolName, input } = prompt.action;
    // Extra permissions (network, additional directories) differ from what the tool call shows.
    const call = kind === 'permissions' || kind === 'network' ? undefined : this.tools.get(toolCallId);
    const tool = call?.tool ?? toolName ?? kind ?? 'unknown';
    const text = call?.input ?? (typeof input === 'string' ? input : input === undefined ? undefined : JSON.stringify(input));
    const frame = toolFrame(this.runtime, { kind: 'tool_call_started', callId: toolCallId, tool, input: text });
    const native = line(record.body.native?.reason) ?? (title === tool || title === text ? undefined : line(title));
    // Claude titles a Bash request with the command's own description, which the input already shows.
    const reason = native === frame.action?.description ? undefined : native;
    const requestId = `approval-${++this.sequence}`;
    this.pending.set(requestId, record.id);
    this.emit('approval', { requestId, callId: frame.callId, tool: frame.tool, action: frame.action, input: frame.input, inputTruncated: frame.inputTruncated,
      ...(reason === undefined ? {} : { reason: clip(reason, reasonBytes).text }),
      // Claude reports a subagent's request on the root lane; its tool call has the real one.
      subagent: this.fromSubagent(record) || this.tools.get(toolCallId)?.subagent === true });
    this.onChange();
    return true;
  }

  async decide({ requestId, decision, reason }) {
    const nativeId = this.pending.get(requestId);
    if (nativeId === undefined) return { kind: 'rejected', code: 'not_pending' };
    if (decision !== 'allow' && decision !== 'deny') return { kind: 'rejected', code: 'invalid_input' };
    let outcome = await this.session.answerApproval(nativeId, decision === 'allow' ? { kind: 'allow_once' }
      : { kind: 'reject', ...(line(reason) ? { reason } : {}) });
    // A runtime can offer cancellation as its only one-time refusal.
    if (decision === 'deny' && outcome.kind === 'rejected' && outcome.code === 'unsupported') outcome = await this.session.answerApproval(nativeId, { kind: 'cancel' });
    if (outcome.kind === 'answered') {
      this.close(requestId, decision === 'allow' ? 'allowed' : 'denied');
      return { kind: 'accepted' };
    }
    if (['unknown_request', 'already_resolved'].includes(outcome.code)) this.close(requestId, 'withdrawn');
    return { kind: 'rejected', code: outcome.code, reason: outcome.reason };
  }

  close(requestId, outcome) {
    if (!this.pending.delete(requestId)) return;
    this.emit('approval_closed', { requestId, outcome });
    this.onChange();
  }
}
