// Offline provider and minimal structured job extension for real pi RPC tests.
import { createAssistantMessageEventStream } from '@earendil-works/pi-ai';
export default function fixture(pi) {
  const jobs = new Map();
  let sequence = 0;
  function publish(ctx) {
    ctx.ui.setStatus('pi-base:jobs', JSON.stringify({ v: 1, jobs: [...jobs.values()].map(job => job.snapshot) }));
  }
  pi.on('session_shutdown', () => { for (const { timer } of jobs.values()) clearTimeout(timer); jobs.clear(); });
  pi.registerTool({ name: 'fixture_job', label: 'Fixture job', description: 'Start a deterministic background job',
    parameters: { type: 'object', properties: { kind: { type: 'string' }, title: { type: 'string' } }, required: ['kind', 'title'] },
    async execute(callId, args, signal, onUpdate, ctx) {
      const id = `job-${++sequence}`;
      const timer = setTimeout(() => {
        jobs.delete(id);
        publish(ctx);
        pi.sendMessage({ customType: 'pi-base-job-result', content: 'RECEIPT', display: true,
          details: { jobs: [{ id, outcome: 'completed', report: 'OFFLINE_OK' }] } }, { triggerTurn: true });
      }, 700 + sequence * 100);
      jobs.set(id, { timer, snapshot: { id, kind: args.kind, status: 'running', turns: 1, toolCalls: 1, activity: 'offline fixture', model: 'fixture' } });
      publish(ctx);
      return { content: [{ type: 'text', text: 'DISPATCHED' }], details: { job: { id, kind: args.kind, summary: args.title } } };
    },
  });
  pi.registerProvider('bridge-offline', {
    api: 'openai-completions', apiKey: 'offline', baseUrl: 'http://127.0.0.1:1',
    models: [{ id: 'fixture', name: 'Fixture', reasoning: false, input: ['text'], cost: { input: 1, output: 2, cacheRead: 0.1, cacheWrite: 0 }, contextWindow: 100000, maxTokens: 1000 }],
    streamSimple(model, context) {
      const stream = createAssistantMessageEventStream();
      const last = context.messages.at(-1);
      const text = typeof last?.content === 'string' ? last.content : (last?.content ?? []).filter(b => b.type === 'text').map(b => b.text).join('');
      const call = (kind, title, i) => ({ type: 'toolCall', id: `call-${sequence}-${i}`, name: 'fixture_job', arguments: { kind, title } });
      let content;
      if (last?.role === 'toolResult') content = [{ type: 'text', text: 'DISPATCHED' }];
      else if (text.includes('RECEIPT')) content = [{ type: 'text', text: 'FINAL_REPORT' }];
      else if (text.includes('PING')) content = [{ type: 'text', text: 'PONG' }];
      else if (text.includes('BEGIN_TWO')) content = [call('subagent', 'First', 1), call('subagent', 'Second', 2)];
      else if (text.includes('BEGIN_SHELL')) content = [call('shell', 'Shell', 1)];
      else if (text.includes('BEGIN_LONG')) content = [{ type: 'text', text: 'x'.repeat(40000) }];
      else content = [call('subagent', 'Child', 1)];
      const message = { role: 'assistant', api: model.api, provider: model.provider, model: model.id, timestamp: Date.now(),
        usage: { input: 100, output: 10, cacheRead: 50, cacheWrite: 0, totalTokens: 160, cost: { input: 0.0001, output: 0.00002, cacheRead: 0.000005, cacheWrite: 0, total: 0.000125 } },
        stopReason: content.some(b => b.type === 'toolCall') ? 'toolUse' : 'stop', content };
      setImmediate(() => {
        stream.push({ type: 'start', partial: { ...message, content: [] } });
        content.forEach((b, i) => {
          if (b.type !== 'text') return;
          stream.push({ type: 'text_start', contentIndex: i, partial: message });
          if (text.includes('BEGIN_LONG')) for (let n = 0; n < 40000; n++) stream.push({ type: 'text_delta', contentIndex: i, delta: 'x', partial: message });
          else stream.push({ type: 'text_delta', contentIndex: i, delta: b.text, partial: message });
          stream.push({ type: 'text_end', contentIndex: i, content: b.text, partial: message });
        });
        stream.push({ type: 'done', reason: message.stopReason, message });
      });
      return stream;
    },
  });
}
