Delegate a self-contained task to a subagent. The call returns immediately after the task is durably accepted; results are delivered automatically. Do not poll.

Usage:
- Use `task` only when the system prompt includes an `<available_subagents>` section and one of the listed subagent types fits the work.
- Provide a short `title` (at most 200 characters).
- Set `subagent_type` to one of the names in `<available_subagents>`. If none fits, handle the work directly.
- A new `task` starts in a fresh session without access to the current conversation. Its `prompt` must be self-contained, specific, and actionable.
- Include the objective, necessary context, relevant scope and boundaries, important constraints, completion criteria, expected deliverable, required output format, and verification instructions when applicable.
- State whether the subagent should modify files, perform read-only research, execute commands, run tests, or verify results.

Result:
- The result confirms that the task started and provides its Job ID and thread_id. Details contain `kind=job.started`, `jobId`, `jobKind=SUBAGENT`, `title`, `agent`, and `threadId`. A separate job receipt delivers the final report.
- If the subagent concurrency limit is reached, the task is not started and returns `not started: the subagent concurrency limit is reached; retry in a later batch`.

Continuing an existing child:
- Pass `thread_id` from an earlier result to continue that child thread on its existing history. Keep the same `subagent_type`; switching roles is not supported.
- A running child rejects continuation because its result will be delivered automatically. A completed child starts a new Job on the same history.

Budget and stopping:
- `max_turns` is an optional interaction-turn soft budget for this invocation; when omitted, the default shown in the system prompt applies. An unfinished child is reminded to return a phase report when the budget is reached.
- Stopping the parent thread also stops its child threads; cancellation receipts are recorded without waking the parent.
