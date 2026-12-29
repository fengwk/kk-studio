Delegate work in a separate thread or follow up in one you started. An append to active work shares its result; resuming an idle thread starts a new job with its earlier context. The receipt gives the Job ID (for cancellation or matching results) and thread ID (for follow-up), not the report.

The outcome arrives separately as `<job_result>`. The soft step budget can prompt a phase report but does not stop the task. A concurrency-limit rejection does not start a task.
