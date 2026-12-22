Run build, test, git, package-manager, move/copy, and external CLI commands.

Shell: the target Daemon's configured shell (default `bash`) in login-command mode (`bash -lc`).

- Use `workdir` to run in another directory rather than embedding `cd` in the command. If omitted, it uses the active turn's frozen Environment directory; an explicit value must be an expanded absolute path on the target Daemon.
- Prefer the dedicated file tools, when available, over shell commands for reading, searching, creating and editing files.
- Waits for exit and returns output and the exit code. Large output is saved to managed temporary storage with a preview and file path.
- `timeout_seconds` defaults to 120 seconds, with a maximum of 86400 seconds (24 hours). At the limit, termination of the command and its process tree is requested.
- Write temporary files and scratch output outside the repository.
