// Offline provider for the opt-in real pi-base smoke procedure.
import { createAssistantMessageEventStream } from '@earendil-works/pi-ai';
export default function provider(pi) {
  let sequence = 0;
  pi.registerProvider('bridge-offline', {
    api: 'openai-completions', apiKey: 'offline', baseUrl: 'http://127.0.0.1:1',
    models: [{ id: 'fixture', name: 'Fixture', reasoning: false, input: ['text'], cost: { input: 1, output: 2, cacheRead: 0.1, cacheWrite: 0 }, contextWindow: 100000, maxTokens: 1000 }],
    streamSimple(model, context) {
      const stream = createAssistantMessageEventStream();
      const last = context.messages.at(-1);
      const text = typeof last?.content === 'string' ? last.content : (last?.content ?? []).filter(b => b.type === 'text').map(b => b.text).join('');
      const call = (name, args) => ({ type: 'toolCall', id: `manual-${++sequence}`, name, arguments: args });
      let content;
      if (last?.role === 'toolResult') content = [{ type: 'text', text: 'DISPATCHED' }];
      else if (/subagent_result|shell_result/.test(text)) content = [{ type: 'text', text: 'FINAL_REPORT' }];
      else if (text.includes('PING')) content = [{ type: 'text', text: 'PONG' }];
      else if (text.includes('CHILD_WORK')) content = [call('shell', { command: 'sleep 1.2; echo OFFLINE_OK' })];
      else if (text.includes('BEGIN_LONG')) content = [{ type: 'text', text: 'x'.repeat(40000) }];
      else if (text.includes('BEGIN_SHELL')) content = [call('shell', { command: 'sleep 1.5; echo OFFLINE_OK', background: true })];
      else if (text.includes('BEGIN')) {
        const task = title => call('task', { subagent_type: 'worker', title, prompt: 'CHILD_WORK' });
        content = text.includes('BEGIN_TWO') ? [task('First'), task('Second')] : [task('Child')];
      } else content = [{ type: 'text', text: 'FINAL_REPORT' }];
      const message = { role: 'assistant', api: model.api, provider: model.provider, model: model.id, timestamp: Date.now(), content,
        usage: { input: 100, output: 10, cacheRead: 50, cacheWrite: 0, totalTokens: 160, cost: { input: 0.0001, output: 0.00002, cacheRead: 0.000005, cacheWrite: 0, total: 0.000125 } }, stopReason: content.some(b => b.type === 'toolCall') ? 'toolUse' : 'stop' };
      setTimeout(() => {
        stream.push({ type: 'start', partial: { ...message, content: [] } });
        content.forEach((b, i) => {
          if (b.type !== 'text') return;
          stream.push({ type: 'text_start', contentIndex: i, partial: message });
          if (text.includes('BEGIN_LONG')) for (let n = 0; n < 40000; n++) stream.push({ type: 'text_delta', contentIndex: i, delta: 'x', partial: message });
          else stream.push({ type: 'text_delta', contentIndex: i, delta: b.text, partial: message });
          stream.push({ type: 'text_end', contentIndex: i, content: b.text, partial: message });
        });
        stream.push({ type: 'done', reason: message.stopReason, message });
      }, 30);
      return stream;
    },
  });
}
