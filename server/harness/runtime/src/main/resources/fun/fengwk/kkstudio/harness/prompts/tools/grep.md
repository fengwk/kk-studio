Search decoded text for a Go regular expression (no lookaround or backreferences) or literal text, and return matching lines. Patterns containing newlines or the regex escape `\n` can match across lines. Directory results use paths relative to the searched directory; results for a single file use its absolute path.

Directory searches respect Git ignore rules. A binary file passed directly is an error. Timeouts and output limits can leave results incomplete; `Not searched` files were not checked.
