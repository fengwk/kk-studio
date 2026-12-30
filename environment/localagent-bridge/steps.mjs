import { boundedName, toolFrame } from './frames.mjs';

const actionBytes = action => {
  if (!action) return 0;
  const { kind, ...details } = action;
  return Math.max(0, Buffer.byteLength(JSON.stringify(details)) - 2);
};

export class Steps {
  constructor(emit, runtime, { now = Date.now, setTimer = setTimeout, clearTimer = clearTimeout, onStart = () => {} } = {}) {
    Object.assign(this, { emit, runtime, now, setTimer, clearTimer, onStart });
    this.number = 0;
    this.meta = {};
    this.calls = new Map();
    this.inputs = new Map();
    this.deliveries = new Set();
    this.boundaries = [];
    this.compactions = 0;
  }
  open(messageId) {
    if (this.current && (this.nativeEnd || (messageId && this.messageId && messageId !== this.messageId) ||
      (this.runtime !== 'pi' && !messageId && this.calls.size && [...this.calls.values()].every(c => c.state === 'ended')))) this.close(true);
    if (!this.current) {
      for (const [inputId, pending] of this.inputs) {
        if (pending.accepted) { this.emit('input', { requestId: pending.requestId }); this.inputs.delete(inputId); }
      }
      this.current = true;
      this.nativeEnd = false;
      this.number++;
      this.stepMeta = { ...this.meta };
      this.bytes = 0;
      this.truncated = false;
      this.calls.clear();
      this.onStart();
    }
    if (messageId) this.messageId = messageId;
  }
  text(type, text, messageId) {
    this.open(messageId);
    if (this.pending && this.pending.type !== type) this.flush();
    let accepted = '';
    for (const character of text) {
      const size = Buffer.byteLength(character);
      if (this.bytes + size > 1 << 20) { this.truncated = true; break; }
      this.bytes += size;
      accepted += character;
    }
    if (!accepted) return;
    this.firstContent ??= this.now();
    this.pending ??= { type, text: '' };
    this.pending.text += accepted;
    if (!this.timer) this.timer = this.setTimer(() => this.flush(), 100);
  }
  flush() {
    this.clearTimer(this.timer);
    this.timer = undefined;
    if (!this.pending) return;
    const { type, text } = this.pending;
    this.pending = undefined;
    let part = '', size = 0;
    for (const character of text) {
      const bytes = Buffer.byteLength(character);
      if (size + bytes > 16 << 10) { this.emit(type, { step: this.number, text: part }); part = ''; size = 0; }
      part += character;
      size += bytes;
    }
    if (part) this.emit(type, { step: this.number, text: part });
  }
  tool(event) {
    if (event.kind === 'tool_call_started') this.open(event.messageId);
    else if (!this.current) this.open();
    this.flush();
    const previous = this.calls.get(event.callId);
    const frame = toolFrame(this.runtime, event, previous);
    this.bytes -= actionBytes(previous?.action);
    for (const field of ['input', 'output']) {
      const value = field === 'output' ? frame.output?.text : frame.input;
      const before = field === 'output' ? previous?.output?.text : previous?.input;
      if (typeof value !== 'string' || value === before) continue;
      this.bytes -= Buffer.byteLength(before ?? '');
      let accepted = '';
      for (const character of value) {
        const size = Buffer.byteLength(character);
        if (this.bytes + size > 1 << 20) { this.truncated = true; break; }
        this.bytes += size;
        accepted += character;
      }
      if (field === 'input') { frame.input = accepted; if (accepted !== value) frame.inputTruncated = true; }
      else { frame.output.text = accepted; frame.output.truncated ||= accepted !== value; }
    }
    if (this.bytes + actionBytes(frame.action) > 1 << 20) {
      frame.action = { kind: frame.action.kind };
      this.truncated = true;
    }
    this.bytes += actionBytes(frame.action);
    this.calls.set(event.callId, frame);
    this.emit('tool', { step: this.number, ...frame });
  }
  boundary() { this.flush(); this.nativeEnd = true; }
  close(continues) {
    this.flush();
    if (!this.current) { this.flushBoundaries(); return; }
    this.emit('step', { step: this.number, continues, ...this.stepMeta, ...this.metrics,
      ...(this.truncated ? { truncated: true } : {}) });
    this.current = false;
    this.nativeEnd = false;
    this.messageId = undefined;
    this.firstContent = undefined;
    this.metrics = {};
    this.flushBoundaries();
  }
  flushBoundaries() {
    for (const [type, fields] of this.boundaries) this.emit(type, fields);
    this.boundaries = [];
  }
  get pendingInputs() { return this.inputs.size > 0; }
  settleInputs() {
    this.close(false);
    for (const pending of this.inputs.values()) if (pending.received) this.emit('input', { requestId: pending.requestId });
    this.inputs.clear();
  }
  inputEvidence(e) {
    const pending = this.inputs.get(e.inputId);
    if (pending && e.kind === 'input_queued') { pending.queued = true; pending.accepted = false; }
    if (pending && (e.kind === 'turn_active' || e.kind === 'user_message' && !pending.queued)) pending.accepted = true;
    if (e.kind === 'input_dropped') this.inputs.delete(e.inputId);
  }
  event(e) {
    if (e.kind === 'compaction_ended' && e.outcome === 'completed') {
      this.compactions++;
      this.boundary();
      this.boundaries.push(['compaction', { trigger: boundedName(e.trigger ?? '', 64) || 'native' }]);
      if (!this.current) this.flushBoundaries();
    } else if (e.kind === 'model' || e.kind === 'effort') {
      const key = e.kind;
      this.meta[key] = e[key];
      if (this.current && !this.nativeEnd) this.stepMeta[key] = e[key];
    } else if (e.kind === 'text_delta') this.text('text', e.text, e.messageId);
    else if (e.kind === 'reasoning' && e.content?.kind === 'text') this.text('thinking', e.content.text, e.messageId);
    else if (['tool_call_started', 'tool_call_input', 'tool_call_ended'].includes(e.kind)) this.tool(e);
  }
}
