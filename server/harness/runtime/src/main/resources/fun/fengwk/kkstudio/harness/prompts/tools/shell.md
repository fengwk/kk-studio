Run a command in the target Daemon's configured shell (default `bash`) in login-command mode (`bash -lc`). Each call starts in its own working directory, defaulting to the frozen execution directory.

Foreground calls wait for output and the exit status. Large output may be returned as a preview with a managed file path. Background calls return a Job ID on acceptance, not completion; the outcome arrives separately as `<job_result>`. Background jobs are managed and stop with their owning conversation; they cannot be detached.
