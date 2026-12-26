Search decoded text and return matching lines. Patterns containing newlines or the regex escape `\n` can match across lines. The search root defaults to the effective working directory. Directory results use paths relative to the search root; direct-file results use an absolute path.

Directory searches respect Git ignore rules. A binary file passed directly is an error. Timeouts and output limits can leave results incomplete; `Not searched` files were not checked.
