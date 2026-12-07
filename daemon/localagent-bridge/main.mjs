import { Console } from 'node:console';
import { serve } from './protocol.mjs';
import { open, probe } from './runtime.mjs';

globalThis.console = new Console(process.stderr, process.stderr);

if (process.argv[2] === '--probe') {
  try {
    process.stdout.write(`${JSON.stringify(await probe(process.argv[3]))}\n`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
} else {
  serve(open);
}
