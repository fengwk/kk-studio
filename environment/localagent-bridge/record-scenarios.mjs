// Offline recording: node build.mjs --test && node record-scenarios.mjs
import { writeFile, mkdir, readFile } from 'node:fs/promises';
import { scenario } from './scenario-support.mjs';
import { registerScenarios } from './scenario-cases.mjs';
const cases = [];
let captured;
registerScenarios((name, options, run) => cases.push({ name, run }), async (runtime, input, onFrame, options = {}) => {
  const frames = await scenario(runtime, input, onFrame, { realPi: '', ...options });
  captured = { runtime, input, frames: frames.filter(f => f.type !== 'result') };
  return frames;
});
const destination = new URL('../../server/harness/agent-local/src/test/resources/bridge-scenarios/', import.meta.url);
await mkdir(destination, { recursive: true });
const recordings = [];
for (const { name, run } of cases) {
  await run(); // Includes exactly the assertions used by scenarios.test.mjs.
  const ids = new Map();
  const normalize = (value, key = '') => {
    if (Array.isArray(value)) return value.map(item => normalize(item, key));
    if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, normalize(v, k)]));
    if (['startedAt', 'endedAt'].includes(key)) return '2026-01-01T00:00:00.000Z';
    if (key === 'decodeMillis') return 1;
    if (typeof value !== 'string') return value;
    if (key === 'nativeSessionId' || /^[0-9a-f]{8}-[0-9a-f-]{27,}$/iu.test(value)) {
      if (!ids.has(value)) ids.set(value, `id-${ids.size + 1}`);
      return ids.get(value);
    }
    // Native failures may mention the fixture's private temporary executable location.
    return value.replace(/(?:[A-Za-z]:)?[^\s"']*bridge-scenario-[^\s"']*/gu, '[fixture-path]');
  };
  const frames = captured.frames.map(f => normalize(f));
  // Text chunk boundaries depend on the timer; canonicalize adjacent chunks without altering steps.
  const canonical = [];
  for (const frame of frames) {
    const previous = canonical.at(-1);
    if (['text', 'thinking'].includes(frame.type) && previous?.type === frame.type && previous.step === frame.step) previous.text += frame.text;
    else canonical.push(frame);
  }
  const chunks = canonical.flatMap(frame => {
    if (!['text', 'thinking'].includes(frame.type)) return [frame];
    const parts = []; let text = '', bytes = 0;
    for (const character of frame.text) {
      const size = Buffer.byteLength(character);
      if (bytes + size > 16384) { parts.push({ ...frame, text }); text = ''; bytes = 0; }
      text += character; bytes += size;
    }
    parts.push({ ...frame, text }); return parts;
  });
  const packed = chunks.map((frame, index) => {
    frame.seq = index + 1;
    if (['text', 'thinking'].includes(frame.type) && /^x+$/u.test(frame.text)) {
      const { text, ...rest } = frame;
      return { ...rest, textRepeat: { value: 'x', count: text.length } };
    }
    return frame;
  });
  recordings.push({ name, runtime: captured.runtime, input: captured.input, frames: packed });
  console.log(`${name}: ${packed.length} frames, ${packed.filter(f => f.type === 'step').length} steps`);
}
const serialized = JSON.stringify({ source: 'environment/localagent-bridge/scenario-cases.mjs; node build.mjs --test && node record-scenarios.mjs', scenarios: recordings }, null, 2) + '\n';
const output = new URL('scenarios.json', destination);
if (process.argv.includes('--check')) {
  const existing = await readFile(output, 'utf8');
  if (existing !== serialized) {
    console.error('scenarios.json does not match current bridge output; run node record-scenarios.mjs');
    process.exitCode = 1;
  } else {
    console.log('scenarios.json matches current bridge output');
  }
} else {
  await writeFile(output, serialized);
}
