Find files by glob pattern.

- `pattern` is required: `*.ts` matches names at any depth, `src/*.ts` starts at path, and `**/src/*.ts` includes nested src directories. `*` does not cross `/`; use `*` for all files. Leading `./` is ignored, but `./` alone is invalid.
- `path` is a focused directory, absolute or relative to optional `workdir`; omitted path uses workdir, which defaults to the frozen execution directory. Avoid `/` or the home directory.
- Searches respect `.gitignore` and `.git/info/exclude`, with separate scopes for nested repositories; outside Git only ignore files at or below path apply. Hidden files are included, `.git` and encountered symlinks are skipped. Ignored-path hints appear when nothing matches; explicitly select an ignored directory to search inside it.
- Results are relative to path. Resolve them against that same directory when using read to inspect context; use grep for content matching.
- A final `Not searched` section counts unreadable paths and lists at most 10 per reason. These paths were not checked, not confirmed absent.
- `limit` defaults to 1000 (also for 0), maximum 100000; more than limit results reports truncation. `timeout_seconds` defaults to 15 and returns partial results on timeout. Narrow path or the pattern before raising either limit.
