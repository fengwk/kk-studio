Run a command in the environment's configured shell (default `bash`) as a login command (`bash -lc`). Each call is a new process that starts in its own `workdir` and inherits no directory or variables from earlier calls.

Foreground calls wait for output and the exit status. Large output may be returned as a preview with a managed file path. Background calls return a Job ID on acceptance, not completion; the outcome arrives separately as `<job_result>`. Background jobs are managed and stop with their owning conversation; they cannot be detached.
