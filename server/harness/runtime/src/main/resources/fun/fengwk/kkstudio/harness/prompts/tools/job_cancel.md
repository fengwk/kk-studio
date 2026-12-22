Stop one or more background tasks you started.

- Pass `ids` with Job IDs from the start confirmation or `job_list`.
- Stopping a subagent also stops the tasks it started. Other tasks keep running.
- A cancelled task is recorded but does not resume your work. If a task finished before the request, its original result stands.
