Search file contents and return matching lines.

- `pattern` is a Go regular expression unless `literal: true`; `ignore_case` defaults to false. Newlines or the regex escape `\n` (`\\n` in JSON) automatically enable cross-line matching; no multiline parameter is needed.
- `path` is a file or focused directory, absolute or relative to optional `workdir`; omitted path uses workdir, which defaults to the frozen execution directory. Avoid `/` or the home directory.
- `include` filters directory files: `*.ts` matches names at any depth, `src/*.ts` starts at path, and `**/src/*.ts` includes nested src directories. `*` does not cross `/`; leading `./` is ignored, but `./` alone is invalid. A direct file ignores include.
- Searches respect `.gitignore` and `.git/info/exclude`, with separate scopes for nested repositories; outside Git only ignore files at or below path apply. Hidden files are included, `.git` and encountered symlinks are skipped. Ignored-path hints appear when nothing matches; explicitly select an ignored directory to search inside it.
- Text uses the same decoding as read, including U+FFFD for invalid bytes. A direct binary or unusable encoding is an error. The final `Not searched` section counts unchecked files by reason, with at most 10 paths per reason; binary files have counts only.
- `limit` defaults to 100 (also for 0), maximum 100000; reaching it warns that more matches may exist. `timeout_seconds` defaults to 15; timeout returns partial results. Narrow path or the pattern before raising either limit.
- Directory result paths are relative to path; direct-file results are absolute. Matches locate candidates: use read with the same search root to inspect context before editing.
