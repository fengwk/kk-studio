// Test-only bundle using OAR sessions with a scripted runtime or fake executable.
import { scriptedRuntime } from '@botiverse/oar/testing';
import { open } from './runtime.mjs';
import { serve } from './protocol.mjs';

const runtime = scriptedRuntime({
  turn: async ({ input, options, say, think, tool, signal, exit }) => {
    if (input === 'stress') {
      for (let call = 0; call < 2000; call++) {
        for (let fragment = 0; fragment < 50; fragment++) say('x');
        await tool('read', '{}', () => [{ type: 'text', text: 'ok' }]);
      }
      say('DONE');
      return;
    }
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
      for (let i = 0; i < 160; i++) { say(text); await tool('read', '{}', () => []); }
      return;
    }
    say(`fixture:${input}:${options.resume ?? 'new'}`);
    if (input === 'wait-for-abort' || input === 'lost-steer-receipt') {
      await new Promise(resolve => signal.addEventListener('abort', resolve, { once: true }));
    }
    if (input === 'exit-without-end') exit(42);
  },
});
serve(async plan => {
  if (!plan.runtime) {
    const session = await runtime.session({ kind: 'available', via: 'bundled' }, {
      cwd: plan.cwd,
      resume: plan.nativeSessionId === 'wrong-session-id' ? 'unexpected-id' : plan.nativeSessionId,
    });
    if (plan.input !== 'lost-steer-receipt') return session;
    return {
      ...session,
      async deliver(input, options) {
        const outcome = await session.deliver(input, options);
        if (outcome.result?.kind === 'accepted') throw new Error('fixture lost the steer receipt after acceptance');
        return outcome;
      },
    };
  }
  const session = await open(plan);
  if (plan.input !== 'fixture pressure') return session;
  return {
    ...session,
    async dispose() {
      await session.dispose();
      // Inspect OAR's public log after the live notification and retention pass.
      const frames = session.records().filter(record => record.kind === 'frame');
      const clipped = frames.filter(record => record.body.elided && record.body.native === null);
      console.error(JSON.stringify({
        clippedText: clipped.some(record => record.body.events.some(event => event.kind === 'text_delta' && event.text)),
        clippedTool: clipped.some(record => record.body.events.some(event =>
          event.kind === 'tool_call_started' && !Object.hasOwn(event, 'input'))),
        retainedNativeBytes: frames.reduce((bytes, { body }) =>
          bytes + (body.native == null ? 0 : Buffer.byteLength(JSON.stringify(body.native))), 0),
      }));
    },
  };
});
