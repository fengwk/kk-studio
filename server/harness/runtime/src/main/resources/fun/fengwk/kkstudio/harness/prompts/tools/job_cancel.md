Request cancellation of one or more background jobs owned by the current thread. The reply reports the outcome for each Job ID; acceptance is not confirmation that the job has stopped.

Stopping a subagent also stops its child jobs. A cancelled job does not deliver a separate result to resume work. If a job finished first, its original result still stands.
