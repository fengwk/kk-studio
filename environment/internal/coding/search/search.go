// Package search is the in-process file search used by fs.find-files and fs.grep. Traversal and
// matching stream in deterministic path order under bounded memory budgets.
package search

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
)

// SearchOutcome contains deterministic results and the reason an incomplete scan stopped.
type SearchOutcome struct {
	BinaryCount        int
	TooLarge           []string
	TooLargeCount      int
	Results            []string
	ResultCount        int
	Skipped            []string
	SkippedCount       int
	Rejected           []string
	RejectedCount      int
	IgnoreSkipped      []string
	IgnoreSkippedCount int
	Incomplete         bool
	StopReason         string
	BudgetReason       string
	LimitReached       bool
}

// RejectedError reports a file given directly as path whose declared text encoding the codec
// cannot use.
type RejectedError struct {
	Path string
	Err  error
}

func (e *RejectedError) Error() string { return e.Err.Error() }

// Unwrap returns the codec failure.
func (e *RejectedError) Unwrap() error { return e.Err }

// PatternError reports a regex or glob the caller has to correct.
type PatternError struct {
	Kind string // "regex" or "glob"
	Err  error
}

func (e *PatternError) Error() string { return "invalid " + e.Kind + ": " + e.Err.Error() }

// Unwrap returns the syntax failure.
func (e *PatternError) Unwrap() error { return e.Err }

// FindContext returns available paths when a deadline expires and a cancellation error when canceled.
func FindContext(ctx context.Context, root, glob string, limit int) (SearchOutcome, error) {
	var results []string
	outcome, err := FindStream(ctx, root, glob, limit, func(rel string) error {
		results = append(results, rel)
		return nil
	})
	if err != nil {
		return SearchOutcome{}, err
	}
	outcome.Results = results
	return outcome, nil
}

// FindStream streams matched paths in deterministic path order directly to emit without retaining
// all discovered files in memory.
func FindStream(ctx context.Context, root, glob string, limit int, emit func(string) error) (SearchOutcome, error) {
	return findStreamWithReader(ctx, root, glob, limit, defaultDirReader, emit)
}

func findStreamWithReader(ctx context.Context, root, glob string, limit int, readDir dirBatchReader, emit func(string) error) (SearchOutcome, error) {
	if limit < 0 {
		return SearchOutcome{}, errors.New("limit cannot be negative")
	}
	var outcome SearchOutcome
	emitted := 0
	var emitErr error
	walkOutcome, err := walkOrdered(ctx, root, glob, readDir, func(rel string) (bool, error) {
		if limit > 0 && emitted >= limit {
			outcome.LimitReached = true
			return true, nil
		}
		if emit != nil {
			if err := emit(rel); err != nil {
				emitErr = err
				return true, err
			}
		}
		emitted++
		return false, nil
	})
	if emitErr != nil {
		return SearchOutcome{}, emitErr
	}
	if err != nil {
		return SearchOutcome{}, err
	}
	outcome.ResultCount = emitted
	outcome.Skipped = walkOutcome.skipped
	outcome.SkippedCount = walkOutcome.skippedCount
	outcome.IgnoreSkipped = walkOutcome.ignored
	outcome.IgnoreSkippedCount = walkOutcome.ignoredCount
	switch {
	case walkOutcome.timedOut:
		outcome.Incomplete = true
		outcome.StopReason = "TIMED_OUT"
	case walkOutcome.budgetReason != "":
		outcome.Incomplete = true
		outcome.StopReason = "BUDGET_EXCEEDED"
		outcome.BudgetReason = walkOutcome.budgetReason
	case outcome.LimitReached:
		outcome.StopReason = "LIMIT"
	}
	return outcome, nil
}

// GrepContextWithReadLease holds each file's host lease while scanning its contents.
func GrepContextWithReadLease(ctx context.Context, root, pattern string, literal, ignoreCase bool, glob string, limit int, acquire func(string) (func(), error)) (SearchOutcome, error) {
	var results []string
	outcome, err := GrepStreamWithReadLease(ctx, root, pattern, literal, ignoreCase, glob, limit, acquire, func(record string) error {
		results = append(results, record)
		return nil
	})
	if err != nil {
		return outcome, err
	}
	outcome.Results = results
	return outcome, nil
}

// GrepStreamWithReadLease streams matching records in deterministic path order directly to emit,
// holding each file's read lease while opening and reading it.
func GrepStreamWithReadLease(ctx context.Context, root, pattern string, literal, ignoreCase bool, glob string, limit int, acquire func(string) (func(), error), emit func(string) error) (SearchOutcome, error) {
	if limit < 0 {
		return SearchOutcome{}, errors.New("limit cannot be negative")
	}
	spec, err := compilePattern(pattern, literal, ignoreCase)
	if err != nil {
		return SearchOutcome{}, err
	}
	resolved, err := resolveSearchRoot(root)
	if err != nil {
		return SearchOutcome{}, err
	}
	if resolved.isGitMetadata {
		return SearchOutcome{}, nil
	}
	scan := &grepScan{
		ctx:        ctx,
		spec:       spec,
		acquire:    acquire,
		root:       resolved.path,
		directFile: !resolved.isDir,
		limit:      limit,
		emit:       emit,
	}
	return scan.run(root, glob)
}

// fileReader returns the bytes of one file together with the release for them, and reports a
// read that stopped at the deadline.
type fileReader func(ctx context.Context, path string) (data []byte, release func(), timedOut bool, err error)

// grepContextWithReader scans discovered files in deterministic order through a test fileReader
// and never opens a later file after reaching limit.
func grepContextWithReader(ctx context.Context, root, pattern string, literal, ignoreCase bool, glob string, limit int, read fileReader) (SearchOutcome, error) {
	if limit < 0 {
		return SearchOutcome{}, errors.New("limit cannot be negative")
	}
	spec, err := compilePattern(pattern, literal, ignoreCase)
	if err != nil {
		return SearchOutcome{}, err
	}
	resolved, err := resolveSearchRoot(root)
	if err != nil {
		return SearchOutcome{}, err
	}
	if resolved.isGitMetadata {
		return SearchOutcome{}, nil
	}
	var results []string
	scan := &grepScan{
		ctx:        ctx,
		spec:       spec,
		read:       read,
		root:       resolved.path,
		directFile: !resolved.isDir,
		limit:      limit,
		emit: func(record string) error {
			results = append(results, record)
			return nil
		},
	}
	outcome, err := scan.run(root, glob)
	outcome.Results = results
	return outcome, err
}

// addBoundedPath records one unsearched path, incrementing total count while retaining at most
// maxHintPaths smallest entries in sorted order.
func addBoundedPath(paths *[]string, count *int, path string, less func(a, b string) bool) {
	*count++
	current := *paths
	if len(current) >= maxHintPaths && !less(path, current[maxHintPaths-1]) {
		return
	}
	idx := sort.Search(len(current), func(i int) bool { return !less(current[i], path) })
	if len(current) < maxHintPaths {
		current = append(current, "")
	}
	copy(current[idx+1:], current[idx:])
	current[idx] = path
	*paths = current
}

// resolveGrepRoot returns the physical search root and reports whether it names a file rather
// than a directory.
func resolveGrepRoot(root string) (string, bool, error) {
	absolute, err := filepath.Abs(root)
	if err != nil {
		return "", false, err
	}
	if absolute, err = filepath.EvalSymlinks(absolute); err != nil {
		return "", false, err
	}
	info, err := os.Stat(absolute)
	if err != nil {
		return "", false, err
	}
	return absolute, !info.IsDir(), nil
}

// patternSpec is one compiled grep pattern: the regular expression plus the literal fragment that
// lets a scan skip text without running RE2.
type patternSpec struct {
	text       string
	literal    bool
	ignoreCase bool
	multiline  bool
	re         *regexp.Regexp
	required   []byte
}

// compilePattern builds the matcher for one pattern. A case-sensitive literal that cannot span
// lines needs no regular expression at all.
func compilePattern(pattern string, literal, ignoreCase bool) (patternSpec, error) {
	spec := patternSpec{text: pattern, literal: literal, ignoreCase: ignoreCase, multiline: crossLinePattern(pattern, literal, ignoreCase)}
	caseFoldRegex := literal && ignoreCase && !ascii(pattern)
	if spec.multiline || !literal || caseFoldRegex {
		body := pattern
		if literal {
			body = regexp.QuoteMeta(pattern)
		}
		flags := "(?m)"
		if ignoreCase {
			flags = "(?im)"
		}
		re, err := regexp.Compile(flags + "(?:" + body + ")")
		if err != nil {
			return patternSpec{}, &PatternError{Kind: "regex", Err: err}
		}
		spec.re = re
		if !literal && !ignoreCase {
			spec.required = requiredLiteralPattern(pattern)
		}
	}
	return spec, nil
}

func stringLess(a, b string) bool { return strings.Compare(a, b) < 0 }
