import assert from 'node:assert/strict';
export function assertOrder(frames) {
  const jobs = new Map();
  let step = 1, open = false, previous;
  for (const frame of frames) {
    if (frame.type === 'job') {
      const { jobId, status } = frame.job;
      const terminal = !['RUNNING', 'STOPPING'].includes(status);
      if (jobs.get(jobId) === true) assert.equal(status, 'RUNNING', `duplicate terminal/update: ${jobId}`);
      jobs.set(jobId, terminal);
    }
    if (frame.type === 'ended') assert([...jobs.values()].every(Boolean), 'ended with live jobs');
    if (['text', 'thinking', 'tool'].includes(frame.type)) {
      assert.equal(frame.step, step);
      open = true;
    } else if (frame.type === 'step') {
      assert.equal(frame.step, step++);
      open = false;
    } else if (['input', 'waiting', 'resumed', 'ended', 'compaction'].includes(frame.type)) {
      assert.equal(open, false, frame.type);
      if (frame.type === 'waiting') assert.equal(previous?.continues, false);
    }
    if (frame.type !== 'job' && frame.type !== 'result') previous = frame;
  }
  assert.equal(open, false);
}
