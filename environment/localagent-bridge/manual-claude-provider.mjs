// Local-only Anthropic Messages fixture for the opt-in real Claude smoke run.
import { createServer } from 'node:http';
const flatten = value => typeof value === 'string' ? value : (value ?? []).map(b => b.type === 'text' ? b.text : b.type === 'tool_result' ? `TOOL_RESULT ${flatten(b.content)}` : '').join('\n');
export async function offlineAnthropic() {
  let sequence = 0;
  const server = createServer(async (request, response) => {
    let body = '';
    for await (const part of request) body += part;
    if (!request.url.startsWith('/v1/messages') || request.url.includes('count_tokens')) {
      response.writeHead(200, { 'content-type': 'application/json' }); response.end(JSON.stringify({ input_tokens: 10 })); return;
    }
    const query = JSON.parse(body);
    const tools = (query.tools ?? []).map(t => t.name);
    const messages = (query.messages ?? []).filter(message => !/^# Environment/u.test(flatten(message.content).trim()));
    const rawText = flatten(messages.at(-1)?.content);
    const text = rawText.replace(/<system-reminder>[\s\S]*?<\/system-reminder>/gu, '').trim();
    const use = (name, input) => ({ type: 'tool_use', id: `toolu_${++sequence}`, name, input });
    let content;
    if (!tools.length) content = [{ type: 'text', text: 'Offline title' }];
    else if (/task-notification|task_notification/u.test(rawText)) content = [{ type: 'text', text: 'FINAL_REPORT' }];
    else if (text.includes('TOOL_RESULT')) {
      if (text.includes('running in background') && JSON.stringify(query.messages).includes('BEGIN_RACE')) content = [use('Bash', { command: 'sleep 1.5; echo FOREGROUND', description: 'foreground fixture' })];
      else content = [{ type: 'text', text: 'DISPATCHED' }];
    } else if (text.includes('CHILD_WORK')) content = [use('Bash', { command: 'sleep 1.5; echo CHILD_OK', description: 'child fixture' })];
    else if (text.includes('BEGIN_AGENT')) content = [use(tools.includes('Agent') ? 'Agent' : 'Task', { description: 'child fixture', prompt: 'CHILD_WORK', subagent_type: 'general-purpose', run_in_background: true })];
    else if (text.includes('BEGIN')) {
      const bash = index => use('Bash', { command: `sleep ${text.includes('RACE') ? '0.4' : index === 1 ? '2' : '3'}; echo BG_OK`, description: `background ${index}`, run_in_background: true });
      content = text.includes('TWO') ? [bash(1), bash(2)] : [bash(1)];
    } else content = [{ type: 'text', text: text.includes('PING') ? 'PONG' : 'OK' }];
    const stop = content.some(b => b.type === 'tool_use') ? 'tool_use' : 'end_turn';
    const message = { id: `msg_${++sequence}`, type: 'message', role: 'assistant', model: query.model, content, stop_reason: stop, stop_sequence: null,
      usage: { input_tokens: 20, output_tokens: 5, cache_read_input_tokens: 0, cache_creation_input_tokens: 0 } };
    if (!query.stream) { response.writeHead(200, { 'content-type': 'application/json' }); response.end(JSON.stringify(message)); return; }
    response.writeHead(200, { 'content-type': 'text/event-stream' });
    const event = (type, fields) => response.write(`event: ${type}\ndata: ${JSON.stringify({ type, ...fields })}\n\n`);
    event('message_start', { message: { ...message, content: [], stop_reason: null } });
    content.forEach((block, index) => {
      event('content_block_start', { index, content_block: block.type === 'text' ? { type: 'text', text: '' } : { ...block, input: {} } });
      event('content_block_delta', { index, delta: block.type === 'text' ? { type: 'text_delta', text: block.text } : { type: 'input_json_delta', partial_json: JSON.stringify(block.input) } });
      event('content_block_stop', { index });
    });
    event('message_delta', { delta: { stop_reason: stop, stop_sequence: null }, usage: { output_tokens: 5 } });
    event('message_stop', {}); response.end();
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  return { url: `http://127.0.0.1:${server.address().port}`, close: () => new Promise(resolve => { server.closeAllConnections(); server.close(resolve); }) };
}
