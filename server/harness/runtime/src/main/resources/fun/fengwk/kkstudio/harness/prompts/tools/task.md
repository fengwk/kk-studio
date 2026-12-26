Delegate a task to a subagent in its own thread, or send input to a thread you started. Input appended to a running task shares its result; input to an idle thread starts a new task with its earlier context.

A start receipt gives the Job ID and thread ID, not a finished report. The outcome arrives separately as `<job_result>`. The soft step budget can prompt a phase report but does not stop the task. A concurrency-limit rejection does not start a task.
