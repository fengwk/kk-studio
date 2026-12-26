Read a text file, list a directory, or return supported media. Accepts paths on the environment and managed `resource://files/<uuid>` URIs; a managed resource is not a file on the environment.

Text is returned as `number|content` lines with metadata such as `ends_with_newline` and LSP support. Only the text after the first `|` on a numbered line is file content. Undecodable bytes appear as U+FFFD. For truncated text, continue with the exact coordinates in `Next:`. Directory listings can also be paginated; supported media may be returned as attachments.
