Go to the definition of a symbol at a given position.

Usage:
- Use `line` to identify the target line; positions start at 1, consistent with `read`.
- `character` is optional and also starts at 1. Default: `1`.
- `path` may be absolute or relative to optional `workdir`; `workdir` itself may be relative to the frozen execution directory. URI paths are unchanged.
- Prefer this for known-symbol navigation and third-party API inspection, not for broad repository text search.
- If definition lookup is unavailable for the selected server, the tool call returns a clear error; use `grep` or `read` to locate definitions manually.

Examples:
- `lsp_goto_definition({ path: "/srv/project/packages/web/src/example.ts", line: 45, character: 15 })`
- `lsp_goto_definition({ path: "C:/src/project/src/example.ts", line: 45 })`
