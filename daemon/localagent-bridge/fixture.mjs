// Test-only bundle using OAR's production Session surface without any native CLI.
import { scriptedRuntime } from '@botiverse/oar/testing';
import { serve } from './protocol.mjs';

const runtime = scriptedRuntime({
  turn: async ({ input, options, say, think, tool, signal, exit }) => {
    if (input === 'projection') {
      say('A🙂漢'.repeat(7000));
      think('R'.repeat(40 * 1024));
      await tool('Read', 'I'.repeat(1800), () => [
        { type: 'text', text: 'T'.repeat(9 * 1024 * 1024) },
        { type: 'image', source: { type: 'base64', media_type: 'image/png', data: 'BASE64_SECRET_MARKER' } },
        { type: 'custom', value: 'OTHER_SECRET_MARKER' },
      ]);
      return;
    }
    if (input === 'burst') {
      const text = 'x'.repeat(64 * 1024);
      for (let i = 0; i < 160; i++) say(text);
      return;
    }
    say(`fixture:${input}:${options.resume ?? 'new'}`);
    if (input === 'wait-for-abort') await new Promise(resolve => signal.addEventListener('abort', resolve, { once: true }));
    if (input === 'exit-without-end') exit(42);
  },
});
serve(plan => runtime.session({ kind: 'available', via: 'bundled' }, {
  cwd: plan.cwd,
  resume: plan.nativeSessionId === 'wrong-session-id' ? 'unexpected-id' : plan.nativeSessionId,
}));
