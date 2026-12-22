Perform exact replacements in an existing text file; prefer write for new files or intentional whole-file replacement.

- Read first. Copy only content after the first `|` on numbered lines, excluding headers and line prefixes. The final newline is not an extra numbered line: include it when matching the end of a file whose `ends_with_newline` is yes.
- `path` may be absolute or relative to optional `workdir`; relative workdir resolves from the frozen execution directory. Only regular text files are supported; symlinks resolve to the real file shown in approval.
- Put independent changes to one file in one non-empty `edits` array. Every entry matches the original snapshot, not earlier replacements in the batch.
- `old_string` must be non-empty and found exactly once unless `replace_all: true` replaces every occurrence. `new_string` may be empty for deletion. Include enough exact context to disambiguate matches.
- All expanded matches must be non-overlapping, including replace_all matches. Any validation or overlap failure rejects the whole batch before writing. Unchanged entries are still validated and counted; a batch with no effective change fails.
- Matching normalizes CRLF/CR/LF to LF, but does not trim other whitespace. Writes preserve the file's encoding, BOM and existing line endings. In mixed-ending files, replacements reuse consumed endings in order and additional breaks use LF; changing the effective encoding requires write. Undecodable bytes appear as U+FFFD (�); untouched bytes are preserved, while replacements retaining decode loss produce an approval and result warning.
- Separate edit/write calls on the same file run in order against the preceding result and are not atomic together. Wait for success before a dependent call; a later failure does not undo an earlier success.
- Approval shows the real diff and checks SHA-256 for drift before writing. Oversized reviews fail before modifying the file; split them into smaller calls.
