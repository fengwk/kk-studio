export class Convergence {
  constructor({ emit, steps, jobs, approvals, finish, stopJobs, graceMillis = 5000, idleMillis = 2 * 60 * 60 * 1000, setTimer = setTimeout, clearTimer = clearTimeout }) {
    Object.assign(this, { emit, steps, jobs, approvals, finish, stopJobs, graceMillis, idleMillis, setTimer, clearTimer });
    this.running = true;
    this.receiptPending = false;
  }
  touch() {
    this.clearTimer(this.idle);
    this.idle = undefined;
    // A person deciding on a background task's request is not an idle runtime.
    if (!this.waiting || this.running || !this.jobs.active.size || this.approvals?.size || this.disposed || this.stopping) return;
    this.idle = this.setTimer(async () => {
      this.stopping = true;
      try { await this.stopJobs('TIMED_OUT'); this.steps.close(false); this.finish({ kind: 'completed', code: 'idle_timeout' }); }
      catch { this.finish({ kind: 'failed', code: 'stop_failed' }); }
    }, this.idleMillis);
  }
  start() {
    this.clearTimer(this.idle);
    this.idle = undefined;
    this.clearTimer(this.grace);
    this.grace = undefined;
    this.receiptPending = false;
    if (this.waiting) { this.emit('resumed', {}); this.waiting = false; }
    this.running = true;
  }
  end(outcome) { this.running = false; this.outcome = outcome; this.steps.boundary(); this.check(); }
  check() {
    if (this.disposed || this.stopping || this.running || !this.outcome) return;
    if (this.jobs.active.size) {
      this.clearTimer(this.grace);
      this.grace = undefined;
      this.steps.close(false);
      if (!this.waiting) {
        this.emit('waiting', { jobs: this.jobs.active.size });
        this.waiting = true;
        this.touch();
      }
      return;
    }
    this.clearTimer(this.idle);
    this.idle = undefined;
    if (this.steps.deliveries.size) {
      this.clearTimer(this.grace); this.grace = undefined;
      return;
    }
    if (this.receiptPending || this.steps.pendingInputs) {
      if (!this.grace) this.grace = this.setTimer(() => { this.grace = undefined; if (this.stopping) return; this.receiptPending = false; this.steps.settleInputs(); this.check(); }, this.graceMillis);
      return;
    }
    this.finish(this.outcome);
  }
  dispose() { this.disposed = true; this.clearTimer(this.idle); this.clearTimer(this.grace); }
}
