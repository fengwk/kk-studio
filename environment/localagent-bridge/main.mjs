import { Console } from 'node:console';
import { inventory } from './inventory.mjs';
import { serve } from './protocol.mjs';
import { listModels, open, probe } from './runtime.mjs';

globalThis.console = new Console(process.stderr, process.stderr);

if (process.argv[2] === '--probe') {
  try {
    process.stdout.write(`${JSON.stringify(await probe(process.argv[3]))}\n`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
} else if (process.argv[2] === '--list-models') {
  try {
    process.stdout.write(`${JSON.stringify(await listModels(process.argv[3], process.argv[4]))}\n`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
} else if (process.argv[2] === '--inventory') {
  try {
    process.stdout.write(`${JSON.stringify(await inventory(process.argv[3], process.argv[4], process.argv[5]))}\n`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
} else {
  serve(open);
}
