Use `kk-cli GROUP COMMAND` from the shell. See `kk-cli --help` or `kk-cli GROUP --help`.

- `kk-cli space inspect`: Browse the current space and find public threads.
- `kk-cli agent list`: Find available agents.
- `kk-cli thread status`: Check a public thread; defaults to your public root.
- `kk-cli session history` or `kk-cli session export`: Read thread history or export a session.
- `kk-cli workspace inspect --thread ID`: Check a public thread's actual working directory; threads may share files. Use `workspace` help for checkpoints and diffs.
- `kk-cli env list`: Find available environments. The `env` group also supports cross-environment file copies and remote commands.
- `kk-cli lsp`: Find definitions and workspace symbols or decompile Java classes.
- `kk-cli mcp list`: Discover environment services. Use `kk-cli mcp list SERVER` for tools and arguments.
- `kk-cli plugin list`: Discover configured plugin tools.
