import { Console } from 'node:console';
import { inventory } from './inventory.mjs';
import { MAX_FRAME_BYTES, serve } from './protocol.mjs';
import { listModels, open, probe } from './runtime.mjs';

globalThis.console = new Console(process.stderr, process.stderr);

function writeOneShot(payload, limit = MAX_FRAME_BYTES) {
  const line = `${JSON.stringify(payload)}\n`;
  if (Buffer.byteLength(line) >= limit) {
    throw new Error('bridge one-shot response limit exceeded');
  }
  process.stdout.write(line);
}

function reportOneShotError(error) {
  console.error(error instanceof Error && error.message ? error.message : String(error));
  process.exitCode = 1;
}

if (process.argv[2] === '--probe') {
  try {
    writeOneShot(await probe(process.argv[3]));
  } catch (error) {
    reportOneShotError(error);
  }
} else if (process.argv[2] === '--list-models') {
  try {
    writeOneShot(await listModels(process.argv[3], process.argv[4]));
  } catch (error) {
    reportOneShotError(error);
  }
} else if (process.argv[2] === '--inventory') {
  try {
    writeOneShot(await inventory(process.argv[3], process.argv[4], process.argv[5]));
  } catch (error) {
    reportOneShotError(error);
  }
} else {
  serve(open);
}
