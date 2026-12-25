import { createHash } from 'node:crypto';
import { classifyTool } from '@botiverse/oar/observe';

export function clip(value, limit) {
  const text = typeof value === 'string' ? value : '';
  if (Buffer.byteLength(text) <= limit) return { text, truncated: false };
  const bytes = Buffer.from(text);
  const half = Math.floor(limit / 2);
  const head = bytes.subarray(0, half).toString().replace(/\uFFFD$/u, '');
  const tail = bytes.subarray(bytes.length - half).toString().replace(/^\uFFFD+/u, '');
  return { text: head + tail, truncated: true };
}
export function callId(value) {
  return Buffer.byteLength(value ?? '') <= 256 ? value : `sha256:${createHash('sha256').update(value).digest('hex')}`;
}
// Native names and titles can be whole multi-line commands; history keeps one bounded line.
const oneLine = value => value.replace(/[\s\p{Cc}]+/gu, ' ').trim();
/** Name limits count UTF-16 units. */
export function boundedName(value, limit) {
  return oneLine(value).slice(0, limit).trimEnd().toWellFormed();
}
/** Job titles and activity are limited to 200 code points. */
export function boundedTitle(value) {
  return [...oneLine(value)].slice(0, 200).join('').trimEnd();
}
const count = value => Number.isSafeInteger(value) && value >= 0;

export function toolFrame(runtime, event, previous = {}) {
  const tool = event.tool ?? previous.tool ?? 'unknown';
  const input = event.input ?? previous.input;
  const action = classifyTool(runtime ?? 'scripted', tool, input);
  const state = event.kind === 'tool_call_ended' ? 'ended'
    : event.kind === 'tool_call_input' ? previous.state ?? 'started' : 'started';
  const frame = { ...previous, callId: callId(event.callId), tool: boundedName(tool, 256) || 'unknown', state,
    action: { kind: action.kind, target: action.detail, paths: action.paths, command: action.command, description: action.description } };
  if (typeof input === 'string') {
    const preview = clip(input, 32 << 10);
    frame.input = preview.text;
    if (preview.truncated) frame.inputTruncated = true;
  }
  if (event.kind === 'tool_call_ended') {
    frame.result = ({ success: 'ok', error: 'failed' })[event.result] ?? (['ok', 'failed', 'cancelled'].includes(event.result) ? event.result : 'unknown');
    const blocks = typeof event.content === 'string' ? [{ type: 'text', text: event.content }] : event.content ?? [];
    const text = blocks.filter(b => b.type === 'text').map(b => b.text ?? '').join('');
    frame.output = { ...clip(text, 16 << 10), bytes: Buffer.byteLength(text), images: blocks.filter(b => b.type === 'image').length, other: blocks.filter(b => !['text', 'image'].includes(b.type)).length };
    if (Number.isSafeInteger(event.exitCode)) frame.exitCode = event.exitCode | 0;
    if (Array.isArray(event.fileChanges)) frame.fileChanges = event.fileChanges.slice(0, 32).map(({ path, kind }) => ({ path, status: kind }));
  }
  return frame;
}
export class Metrics {
  constructor(steps, session, runtime, resumed = false) {
    Object.assign(this, { steps, session, runtime });
    this.previous = {};
    this.previousCost = resumed ? undefined : 0;
    this.childCostUnknown = false;
    this.messages = 0;
    this.messageIds = new Set();
  }
  context() {
    const value = this.session.contextUsage?.()?.value;
    if (count(value?.tokens)) this.steps.metrics = { ...this.steps.metrics, context: { tokens: value.tokens, ...(count(value.contextWindow) ? { window: value.contextWindow } : {}) } };
  }
  event(e) {
    if (e.agentPath?.length) { if (e.kind === 'usage') this.childCostUnknown = true; return; }
    if (e.kind === 'task_started' && e.taskType === 'agent') this.childCostUnknown = true;
    if (e.kind === 'usage' && e.usage.tokens) {
      const t = e.usage.tokens, before = this.previous;
      const delta = key => t[key] === undefined ? 0 : Math.max(0, t[key] - (before[key] ?? 0));
      const usage = { input: Math.max(0, delta('input') - delta('cacheRead') - delta('cacheWrite')), output: delta('output'), cacheRead: delta('cacheRead'), cacheWrite: delta('cacheWrite') };
      // Reasoning is part of output, but a runtime can start reporting it after earlier output.
      if (count(t.reasoning)) usage.reasoning = Math.min(delta('reasoning'), usage.output);
      this.previous = { ...t };
      if (['input', 'output', 'cacheRead', 'cacheWrite'].every(key => count(t[key])) && !this.messageUsage && (this.runtime !== 'claude' || this.messages <= 1)) this.steps.metrics = { ...this.steps.metrics, usage };
      this.context();
    }
    if (e.kind === 'turn_ended') { this.messages = 0; this.messageIds.clear(); this.messageUsage = false; }
  }
  native(n) {
    if (this.runtime === 'pi' && n?.type === 'message_update' && /^(text|thinking|toolcall)_delta$/u.test(n.assistantMessageEvent?.type ?? '')) {
      this.steps.open();
      this.steps.firstContent ??= this.steps.now();
    }
    if (this.runtime === 'pi' && n?.type === 'message_end' && n.message?.role === 'assistant') {
      const amount = n.message.usage?.cost?.total;
      if (Number.isFinite(amount)) this.steps.metrics = { ...this.steps.metrics, cost: { amount: String(amount), currency: 'USD' } };
      this.decode();
    }
    if (this.runtime !== 'claude' || n?.parent_tool_use_id) return;
    const event = n?.type === 'stream_event' ? n.event : undefined;
    if (event?.type === 'message_start') { this.messageIds.add(event.message?.id); this.messages = this.messageIds.size; this.steps.open(event.message?.id); this.messageTokens = { ...event.message?.usage }; }
    if (event?.type === 'content_block_delta') this.steps.firstContent ??= this.steps.now();
    if (event?.type === 'message_delta') this.messageTokens = { ...this.messageTokens, ...event.usage };
    if (event?.type === 'message_stop') { this.claudeUsage(this.messageTokens); this.decode(); }
    if (n?.type === 'assistant' && n.message?.usage) {
      this.messageIds.add(n.message.id); this.messages = this.messageIds.size;
      this.steps.open(n.message.id);
      this.claudeUsage(n.message.usage);
      this.decode();
    }
    if (n?.type === 'result' && Number.isFinite(n.total_cost_usd)) {
      const current = n.total_cost_usd;
      if (!this.childCostUnknown && this.messages <= 1 && this.previousCost !== undefined && current >= this.previousCost) this.steps.metrics = { ...this.steps.metrics, cost: { amount: String(current - this.previousCost), currency: 'USD' } };
      this.previousCost = current;
    }
  }
  claudeUsage(u) {
    if (!u || !['input_tokens', 'output_tokens', 'cache_read_input_tokens', 'cache_creation_input_tokens'].every(key => count(u[key]))) return;
    this.messageUsage = true;
    this.steps.metrics = { ...this.steps.metrics, usage: { input: u.input_tokens, output: u.output_tokens, cacheRead: u.cache_read_input_tokens, cacheWrite: u.cache_creation_input_tokens } };
  }
  decode() {
    if (this.steps.firstContent !== undefined) this.steps.metrics = { ...this.steps.metrics, decodeMillis: Math.max(0, this.steps.now() - this.steps.firstContent) };
    this.steps.firstContent = undefined;
  }
}

export function outcomeOf(outcome) {
  const message = outcome?.message ?? outcome?.reason;
  return { kind: ['completed', 'aborted', 'failed', 'handled'].includes(outcome?.kind) ? outcome.kind : 'failed',
    code: outcome?.code, message: message && clip(message, 16 << 10).text };
}
