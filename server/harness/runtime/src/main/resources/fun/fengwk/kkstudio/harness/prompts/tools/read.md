Read a text file, directory, or supported media by path.

- `path` accepts absolute paths, paths relative to optional `workdir`, and `resource://files/<uuid>` managed resources. Relative `workdir` resolves from the frozen execution directory; Daemon receives absolute paths only.
- Text output has a header (`path`, `ends_with_newline`, `range`, optional `encoding`, LSP and truncation metadata), followed by `number|content` lines. Only text after the first `|` is file content.
- Text uses its byte order mark or standard encoding declaration, otherwise UTF-8. Non-UTF-8 encoding is named in the header; invalid byte sequences become U+FFFD (�), as in `edit`.
- `offset` defaults to 1; `limit` defaults to 200 and must be between 1 and 2000. `column_offset` is a 1-based Unicode code-point offset in the first returned line only, defaulting to 1.
- File content is bounded to 50 KiB of UTF-8 per window, excluding line numbers, metadata and line separators. Code points are never split; long lines use the same budget.
- Follow the exact `offset` and optional `column_offset` in the trailing `Next:` notice to continue. The header also preserves `next: line:column`; truncation markers are not file content.
- Directories return sorted, paginated entries with a continuation offset. Supported images use the selected image tier; other supported media return attachments.
