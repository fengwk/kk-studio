import { toolFrame } from './frames.mjs';

export class Steps {
  constructor(emit, runtime, { now = Date.now, setTimer = setTimeout, clearTimer = clearTimeout, onStart = () => {} } = {}) {
    Object.assign(this, { emit, runtime, now, setTimer, clearTimer, onStart });
    this.number = 0;
    this.meta = {};
    this.calls = new Map();
    this.inputs = new Map();
  }
  open(messageId) {
    if (this.current && (this.nativeEnd || (messageId && this.messageId && messageId !== this.messageId) ||
      (this.calls.size && [...this.calls.values()].every(c => c.state === 'ended')))) this.close(true);
    if (!this.current) {
      for (const requestId of this.inputs.values()) this.emit('input', { requestId });
      this.inputs.clear();
      this.current = true;
      this.number++;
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
    for (const field of ['input', 'output']) {
      const value = field === 'output' ? frame.output?.text : frame.input;
      if (typeof value !== 'string' || value === (field === 'output' ? previous?.output?.text : previous?.input)) continue;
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
    this.calls.set(event.callId, frame);
    this.emit('tool', { step: this.number, ...frame });
  }
  boundary() { this.flush(); this.nativeEnd = true; }
  close(continues) {
    this.flush();
    if (!this.current) return;
    this.emit('step', { step: this.number, continues, ...this.meta, ...this.metrics,
      ...(this.truncated ? { truncated: true } : {}) });
    this.current = false;
    this.nativeEnd = false;
    this.messageId = undefined;
    this.firstContent = undefined;
    this.metrics = {};
  }
  event(e) {
    if (e.kind === 'model') this.meta.model = e.model;
    else if (e.kind === 'effort') this.meta.effort = e.effort;
    else if (e.kind === 'text_delta') this.text('text', e.text, e.messageId);
    else if (e.kind === 'reasoning' && e.content?.kind === 'text') this.text('thinking', e.content.text, e.messageId);
    else if (e.kind.startsWith('tool_call_')) this.tool(e);
  }
}
