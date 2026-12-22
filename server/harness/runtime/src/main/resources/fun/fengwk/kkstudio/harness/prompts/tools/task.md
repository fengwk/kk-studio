Delegate a self-contained task to a subagent. The call returns immediately after the task is durably accepted; results are delivered automatically. Do not poll.

Usage:
- Use `task` only when the system prompt includes an `<available_subagents>` section and one of the listed subagent types fits the work.
- For a new task, provide `title` (at most 200 characters), `subagent_type`, and `prompt`.
- Set `subagent_type` to one of the names in `<available_subagents>`. If none fits, handle the work directly.
- A new `task` starts in a fresh session without access to the current conversation. Its `prompt` must be self-contained, specific, and actionable.
- Include the objective, necessary context, relevant scope and boundaries, important constraints, completion criteria, expected deliverable, required output format, and verification instructions when applicable.
- State whether the subagent should modify files, perform read-only research, execute commands, run tests, or verify results.

Result:
- The result confirms that the task started and provides its Job ID and thread_id. Details contain `kind=job.started`, `jobId`, `jobKind=SUBAGENT`, `title`, `agent`, and `threadId`. A separate job receipt delivers the final report.
- If the subagent concurrency limit is reached, the task is not started and returns `not started: the subagent concurrency limit is reached; retry in a later batch`.

Continuing an existing child:
- Pass `thread_id` and `prompt` to continue your directly dispatched child. Omit `subagent_type`; if supplied it must match the original role. Switching roles is not supported. `title` is optional and defaults to the latest Job title.
- A running child receives an appended message on its current execution. The result has `kind=job.appended`, the original `jobId`, and `threadId`; no second Job or receipt is created. Do not supply `max_turns` for an append.
- A completed child starts a new Job on the same history. A stopped child whose execution has not yet converged rejects appends explicitly; wait for convergence before continuing.

Budget and stopping:
- `max_turns` is a positive soft step budget for a built-in subagent Job, using the configured default when omitted. Unfinished tasks are reminded at the budget and every five steps thereafter to report completed work, remaining work, and blockers; this does not forcibly stop them. Local (pi/Claude) subagents have no platform step budget: omit `max_turns`, because the platform cannot inject reminders during their native run.
- Stopping the parent thread also stops its child threads; cancellation receipts are recorded without waking the parent.
