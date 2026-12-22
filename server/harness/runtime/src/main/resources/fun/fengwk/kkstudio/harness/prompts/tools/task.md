Delegate one task to a subagent in its own thread.

- Start a new task with a `subagent_type` from `<available_subagents>`, a short `title`, and a self-contained `prompt`.
- The call returns as soon as the task starts, not when it finishes. When the subagent completes or fails, its report arrives automatically as a `<subagent_result>` and resumes your work. Do not poll, sleep to wait, or redo work that is in progress.
- While waiting for results you need, work only on tasks that do not depend on them. If none remain, end the turn without claiming completion.
- To send more input to a subagent you started, pass its `thread_id` with a `prompt` and omit `subagent_type`; a subagent keeps its role. If its task is still running, the message joins that task and the original task delivers the result. If the task has ended, a new task starts with the earlier context.
- `max_turns` is a soft budget: the subagent is asked for a phase report when it is reached and every five steps after that, but it is not stopped. Omit it when sending a message to a running task and for local (pi or Claude) subagents.
- Stopping this conversation also stops its subagents. A cancelled task is recorded but does not resume your work.
- If the call reports that the subagent concurrency limit is reached, the task was not started; start it again after another task finishes.
