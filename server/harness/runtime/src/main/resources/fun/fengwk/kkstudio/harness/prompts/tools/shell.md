Run build, test, git, package-manager, move/copy, and external CLI commands.

Shell: the target Daemon's configured shell (default `bash`) in login-command mode (`bash -lc`).

- Use `workdir` to run in another directory rather than embedding `cd` in the command. It defaults to the frozen execution directory, and relative values resolve against that directory; no call inherits a previous call's directory.
- Prefer the dedicated file tools, when available, over shell commands for reading, searching, creating and editing files.
- Foreground (default) waits for exit and returns output and the exit code. Large output is saved to managed temporary storage with a preview and file path.
- `background: true` starts the command and returns a Job ID immediately. When it exits, fails, or times out, the result arrives automatically as a `<job_result>` and resumes your work. Do not poll, sleep to wait, or start the command again. While waiting, work only on tasks that do not depend on it; if none remain, end the turn without claiming completion.
- `timeout_seconds` defaults to 120 seconds in foreground and 1800 in background, with a maximum of 86400 seconds (24 hours). At the limit, termination of the command and its process tree is requested.
- Write temporary files and scratch output outside the repository.
- Background commands stop when this conversation is stopped. Do not use them to start services that must keep running.
