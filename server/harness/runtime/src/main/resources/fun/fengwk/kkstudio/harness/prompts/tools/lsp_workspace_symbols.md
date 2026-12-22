Search workspace symbols by name.

- `path` is an existing source file, absolute or relative to optional `workdir`; relative workdir resolves from the frozen execution directory. The file selects the workspace and language server.
- `query` is a nonblank symbol search string; `limit` defaults to 50, with a maximum of 500 (0 displays no results).
- Use this for known or suspected symbol names. For broad text search or unavailable LSP support, use grep or find, then read the relevant context.
