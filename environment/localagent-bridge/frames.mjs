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
export function toolFrame(runtime, event, previous = {}) {
  const tool = event.tool ?? previous.tool ?? 'unknown';
  const input = event.input ?? previous.input;
  const action = classifyTool(runtime, tool, input);
  const frame = { ...previous, callId: callId(event.callId), tool, state: event.kind === 'tool_call_ended' ? 'ended' : 'started',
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
    if (Number.isSafeInteger(event.exitCode)) frame.exitCode = event.exitCode;
    if (Array.isArray(event.fileChanges)) frame.fileChanges = event.fileChanges.slice(0, 32).map(({ path, status }) => ({ path, status }));
  }
  return frame;
}
export function outcomeOf(outcome) {
  return { kind: ['completed', 'aborted', 'failed', 'handled'].includes(outcome?.kind) ? outcome.kind : 'failed',
    code: outcome?.code, message: outcome?.message ?? outcome?.reason };
}
