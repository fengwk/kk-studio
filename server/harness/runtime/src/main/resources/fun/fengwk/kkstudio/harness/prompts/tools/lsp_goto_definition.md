Go to a symbol's definition at a source position.

- `path` is an existing source file, absolute or relative to optional `workdir`; relative workdir resolves from the frozen execution directory. The file selects the workspace and language server.
- `line` is 1-based; `character` is a 1-based Unicode code-point column, defaulting to 1.
- Use this for known-symbol navigation, including external definitions. If unavailable, use grep and read to locate definitions and inspect context.
