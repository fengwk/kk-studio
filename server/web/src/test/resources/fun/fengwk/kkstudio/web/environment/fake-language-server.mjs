// Language server over stdio. A definition resolves to the queried position, and every queried
// position is appended to the file named by the first argument.
import { appendFileSync } from 'node:fs';

const queries = process.argv[2];
let input = Buffer.alloc(0);

function answer(method, params) {
  if (method === 'initialize') {
    return { capabilities: { textDocumentSync: 1, definitionProvider: true } };
  }
  if (method === 'textDocument/definition') {
    const { textDocument, position } = params;
    appendFileSync(queries, `${position.line}:${position.character}\n`);
    return { uri: textDocument.uri, range: { start: position, end: position } };
  }
  return null;
}

process.stdin.on('data', chunk => {
  input = Buffer.concat([input, chunk]);
  for (;;) {
    const head = input.indexOf('\r\n\r\n');
    if (head < 0) return;
    const end = head + 4 + Number(/Content-Length: (\d+)/iu.exec(input.toString('latin1', 0, head))[1]);
    if (input.length < end) return;
    const { id, method, params } = JSON.parse(input.toString('utf8', head + 4, end));
    input = input.subarray(end);
    if (method === 'exit') process.exit(0);
    if (id === undefined) continue;
    const body = JSON.stringify({ jsonrpc: '2.0', id, result: answer(method, params) });
    process.stdout.write(`Content-Length: ${Buffer.byteLength(body)}\r\n\r\n${body}`);
  }
});
