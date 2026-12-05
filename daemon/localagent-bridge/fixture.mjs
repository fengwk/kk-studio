// Test-only bundle using OAR's production Session surface without any native CLI.
import { scriptedRuntime } from '@botiverse/oar/testing';
import { serve } from './protocol.mjs';

const runtime = scriptedRuntime({
  turn: async ({ input, options, say, signal, exit }) => {
    say(`fixture:${input}:${options.resume ?? 'new'}`);
    if (input === 'wait-for-abort') await new Promise(resolve => signal.addEventListener('abort', resolve, { once: true }));
    if (input === 'exit-without-end') exit(42);
  },
});
serve(plan => runtime.session({ kind: 'available', via: 'bundled' }, {
  cwd: plan.cwd,
  resume: plan.nativeSessionId,
}));
