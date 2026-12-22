Decompile an external Java class using JDTLS.

- `path` is a local Java source file, absolute or relative to optional `workdir`; relative workdir resolves from the frozen execution directory. The file selects the workspace, which must use jdtls.
- `target` accepts a jdt:// URI, a symbol/definition output line containing one, a file:// URI, or an absolute or workdir-relative .class path.
- Locate external classes with lsp_workspace_symbols or lsp_goto_definition first. For local source, use read or definition lookup rather than decompilation.
