package search

import "context"

// collectedOutcome pairs a scan summary with the records it streamed.
type collectedOutcome struct {
	SearchOutcome
	Results []string
}

// collectFind and collectGrep adapt the streaming production entries to a slice for assertions.
func collectFind(ctx context.Context, root, glob string, limit int) (collectedOutcome, error) {
	var results []string
	outcome, err := FindStream(ctx, root, glob, limit, func(rel string) error {
		results = append(results, rel)
		return nil
	})
	if err != nil {
		return collectedOutcome{}, err
	}
	return collectedOutcome{SearchOutcome: outcome, Results: results}, nil
}

func collectGrep(ctx context.Context, root, pattern string, literal, ignoreCase bool, glob string, limit int, acquire func(string) (func(), error)) (collectedOutcome, error) {
	var results []string
	outcome, err := GrepStreamWithReadLease(ctx, root, pattern, literal, ignoreCase, glob, limit, acquire, func(record string) error {
		results = append(results, record)
		return nil
	})
	if err != nil {
		return collectedOutcome{SearchOutcome: outcome}, err
	}
	return collectedOutcome{SearchOutcome: outcome, Results: results}, nil
}
