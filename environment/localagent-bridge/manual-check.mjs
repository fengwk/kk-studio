import assert from 'node:assert/strict';
import { mkdir, writeFile } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { scenario } from './scenario-support.mjs';
import { offlineAnthropic } from './manual-claude-provider.mjs';

const [piBaseCopy, piBinary, claudeBinary] = process.argv.slice(2);
if (!piBaseCopy || !piBinary || !claudeBinary) throw new Error('Usage: node manual-check.mjs <read-only pi-base copy> <pi executable> <claude executable>');
const provider = fileURLToPath(new URL('./manual-pi-provider.mjs', import.meta.url));
const text = frames => frames.filter(f => f.type === 'text').map(f => f.text).join('');
let failed = false;
function settled(frames, action, long = false) {
  const outcome = frames.find(frame => frame.type === 'ended').outcome;
  assert.equal(outcome.kind, action === 'abort' ? 'aborted' : 'completed');
  const jobs = new Map(frames.filter(frame => frame.type === 'job').map(frame => [frame.job.jobId, frame.job]));
  if (long) { assert.equal(jobs.size, 0); return; }
  assert(jobs.size > 0);
  for (const job of jobs.values()) assert(['COMPLETED', ...(action === 'abort' || action === 'stop_job' ? ['CANCELLED'] : [])].includes(job.status), `${job.jobId}: ${job.status}`);
}
async function check(name, run) {
  try { const frames = await run(); console.log(`PASS ${name}: ${frames.filter(f => f.type === 'step').length} steps, ${frames.filter(f => f.type === 'job').length} job frames`); }
  catch (error) { failed = true; console.error(`FAIL ${name}: ${error.message}`); }
}
const piOptions = {
  realPi: resolve(piBinary), timeout: 60000,
  settings: { extensions: [join(resolve(piBaseCopy), 'index.ts'), provider] },
  async prepare(home, agent) {
    await mkdir(join(agent, 'agents'));
    await writeFile(join(agent, 'pi-base.json'), JSON.stringify({ defaultAgent: 'parent' }));
    await writeFile(join(agent, 'agents/parent.md'), '---\nname: parent\nsubagents: [worker]\n---\nDelegate once.\n');
    await writeFile(join(agent, 'agents/worker.md'), '---\nname: worker\nmodel: bridge-offline/fixture\ntools: [shell]\n---\nUse the offline shell fixture.\n');
  },
};
for (const [name, input, action] of [['single subagent', 'BEGIN'], ['waiting steer', 'BEGIN', 'steer'], ['waiting abort', 'BEGIN', 'abort'], ['background shell', 'BEGIN_SHELL'], ['two subagents', 'BEGIN_TWO'], ['40000 fragments', 'BEGIN_LONG']]) {
  await check(`pi ${name}`, async () => {
    let sent = false;
    const frames = await scenario('pi', input, (frame, send) => {
      if (frame.type === 'waiting' && action && !sent) { sent = true; send(action === 'steer' ? { type: 'steer', requestId: 'ping', input: 'PING' } : { type: 'abort' }); }
    }, piOptions);
    if (action === 'abort') assert.equal(frames.find(f => f.type === 'ended').outcome.kind, 'aborted');
    else if (input === 'BEGIN_LONG') assert.equal(text(frames), 'x'.repeat(40000));
    else { assert(text(frames).includes('FINAL_REPORT')); if (action === 'steer') assert(text(frames).includes('PONG')); }
    settled(frames, action, input === 'BEGIN_LONG');
    return frames;
  });
}
const api = await offlineAnthropic();
try {
  const options = { timeout: 60000, env: { OAR_CLAUDE_BIN: resolve(claudeBinary), ANTHROPIC_BASE_URL: api.url, ANTHROPIC_API_KEY: 'offline-fixture', CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: '1', DISABLE_AUTOUPDATER: '1', DISABLE_TELEMETRY: '1' } };
  for (const [name, input, action] of [['background Bash', 'BEGIN_BG'], ['background subagent', 'BEGIN_AGENT'], ['waiting steer', 'BEGIN_BG', 'steer'], ['waiting abort', 'BEGIN_BG', 'abort'], ['stop one task', 'BEGIN_TWO', 'stop_job'], ['completion during main step', 'BEGIN_RACE']]) {
    await check(`Claude ${name}`, async () => {
      let sent = false;
      const frames = await scenario('claude', input, (frame, send, frames) => {
        if (frame.type === 'waiting' && action && !sent) {
          sent = true;
          send(action === 'steer' ? { type: 'steer', requestId: 'ping', input: 'PING' } : action === 'stop_job' ? { type: 'stop_job', jobId: frames.find(f => f.type === 'job').job.jobId } : { type: 'abort' });
        }
      }, options);
      if (action === 'abort') assert.equal(frames.find(f => f.type === 'ended').outcome.kind, 'aborted');
      else { assert(text(frames).includes('FINAL_REPORT')); if (action === 'steer') assert(text(frames).includes('PONG')); }
      if (action === 'stop_job') assert(frames.some(f => f.type === 'job' && f.job.status === 'CANCELLED'));
      settled(frames, action);
      return frames;
    });
  }
} finally { await api.close(); }
if (failed) process.exitCode = 1;
