package search

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"

	"github.com/fengwk/kk-studio/environment/internal/textcodec"
)

// maxMultilineFileBytes bounds the files a cross-line pattern scans as one buffer.
const maxMultilineFileBytes = 64 * 1024 * 1024

// grepScan is the running state of one grep invocation streamed over ordered discovery.
type grepScan struct {
	ctx        context.Context
	spec       patternSpec
	acquire    func(string) (func(), error)
	read       fileReader
	root       string
	directFile bool
	limit      int
	// matched counts the matches already charged against limit in multiline mode, where one
	// match can print several lines.
	matched int
	emit    func(string) error
	outcome SearchOutcome
}

func (s *grepScan) run(rawRoot, glob string) (SearchOutcome, error) {
	var scanErr error
	walkOutcome, err := walkOrdered(s.ctx, rawRoot, glob, defaultDirReader, func(rel string) (bool, error) {
		stop, fileErr := s.scanFile(rel)
		if fileErr != nil {
			scanErr = fileErr
			return true, fileErr
		}
		return stop, nil
	})
	s.mergeWalkOutcome(walkOutcome)
	if scanErr != nil {
		return s.outcome, scanErr
	}
	if err != nil {
		return s.outcome, err
	}
	return s.outcome, nil
}

func (s *grepScan) mergeWalkOutcome(walkOutcome walkResult) {
	for _, p := range walkOutcome.skipped {
		addBoundedPath(&s.outcome.Skipped, &s.outcome.SkippedCount, p, pathLess)
	}
	if walkOutcome.skippedCount > len(walkOutcome.skipped) {
		s.outcome.SkippedCount += walkOutcome.skippedCount - len(walkOutcome.skipped)
	}
	s.outcome.IgnoreSkipped = walkOutcome.ignored
	s.outcome.IgnoreSkippedCount = walkOutcome.ignoredCount
	if walkOutcome.timedOut {
		s.markTimedOut()
	} else if walkOutcome.budgetReason != "" && s.outcome.StopReason == "" {
		s.outcome.Incomplete = true
		s.outcome.StopReason = "BUDGET_EXCEEDED"
		s.outcome.BudgetReason = walkOutcome.budgetReason
	}
}

// scanFile scans one file and reports whether the scan must stop.
func (s *grepScan) scanFile(rel string) (bool, error) {
	if err := s.ctx.Err(); err != nil {
		return s.stopAtContext(err)
	}
	path, display := s.fileAndDisplay(rel)
	if s.read != nil {
		return s.scanFileViaReader(path, display)
	}
	if s.spec.multiline {
		return s.scanMultilineLease(path, display)
	}
	return s.scanSingleLineLease(path, display)
}

func (s *grepScan) scanSingleLineLease(path, display string) (bool, error) {
	releaseLease := func() {}
	if s.acquire != nil {
		var err error
		releaseLease, err = s.acquire(path)
		if err != nil {
			if errors.Is(err, context.Canceled) {
				return true, err
			}
			s.addSkipped(display)
			return false, nil
		}
		defer releaseLease()
	}
	f, _, err := openRegular(path)
	if err != nil {
		return s.fileReadError(display, err)
	}
	defer f.Close()

	cr := &contextReader{ctx: s.ctx, r: f}
	decoder, decodeErr := textcodec.NewReader(path, cr)
	if cr.canceled {
		return true, context.Canceled
	}
	if decodeErr != nil {
		if textcodec.IsCodecError(decodeErr) {
			return s.skipRejected(path, decodeErr)
		}
		s.addSkipped(display)
		return false, nil
	}
	if cr.readErr != nil {
		s.addSkipped(display)
		return false, nil
	}

	remaining := 0
	if s.limit > 0 {
		remaining = s.limit - s.outcome.ResultCount
		if remaining <= 0 {
			return s.finishFile(cr.timedOut, true)
		}
	}
	streamRes, err := scanSingleLineStream(s.ctx, decoder, display, s.spec, remaining, s.emitCounted)
	if cr.canceled || errors.Is(err, context.Canceled) {
		return true, context.Canceled
	}
	if err != nil {
		return true, err
	}
	if cr.readErr != nil {
		s.addSkipped(display)
		return false, nil
	}
	if streamRes.tooLarge {
		s.addTooLarge(display)
		return false, nil
	}
	return s.finishFile(cr.timedOut || streamRes.timedOut, streamRes.limitReached)
}

func (s *grepScan) scanMultilineLease(path, display string) (bool, error) {
	info, err := os.Stat(path)
	if err != nil {
		s.addSkipped(display)
		return false, nil
	}
	if info.Size() > maxMultilineFileBytes {
		s.addTooLarge(display)
		return false, nil
	}
	releaseLease := func() {}
	if s.acquire != nil {
		releaseLease, err = s.acquire(path)
		if err != nil {
			if errors.Is(err, context.Canceled) {
				return true, err
			}
			s.addSkipped(display)
			return false, nil
		}
		defer releaseLease()
	}
	data, releaseBuf, readTimedOut, err := readPooledContext(s.ctx, path)
	if err != nil {
		return s.fileReadError(display, err)
	}
	defer releaseBuf()
	if len(data) > maxMultilineFileBytes {
		s.addTooLarge(display)
		return false, nil
	}
	return s.scanMultilineBuffer(path, display, data, readTimedOut, s.ctx)
}

func (s *grepScan) fileReadError(display string, err error) (bool, error) {
	if ctxErr := s.ctx.Err(); ctxErr != nil {
		return s.stopAtContext(ctxErr)
	}
	if errors.Is(err, context.Canceled) || (s.directFile && errors.Is(err, ErrNotRegular)) {
		return true, err
	}
	s.addSkipped(display)
	return false, nil
}

func (s *grepScan) scanFileViaReader(path, display string) (bool, error) {
	if s.spec.multiline {
		info, err := os.Stat(path)
		if err != nil {
			s.addSkipped(display)
			return false, nil
		}
		if info.Size() > maxMultilineFileBytes {
			s.addTooLarge(display)
			return false, nil
		}
	}
	data, release, readTimedOut, err := s.read(s.ctx, path)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return true, err
		}
		s.addSkipped(display)
		return false, nil
	}
	defer release()

	if s.spec.multiline {
		if len(data) > maxMultilineFileBytes {
			s.addTooLarge(display)
			return false, nil
		}
		// Keep context.Background() during in-memory scan so a reader that canceled ctx
		// after returning bytes still finishes the returned buffer before finishFile reports Canceled.
		return s.scanMultilineBuffer(path, display, data, readTimedOut, context.Background())
	}

	decoder, decodeErr := textcodec.NewReader(path, bytes.NewReader(data))
	if decodeErr != nil {
		return s.skipRejected(path, decodeErr)
	}
	remaining := 0
	if s.limit > 0 {
		remaining = s.limit - s.outcome.ResultCount
		if remaining <= 0 {
			return s.finishFile(readTimedOut, true)
		}
	}
	streamRes, err := scanSingleLineStream(context.Background(), decoder, display, s.spec, remaining, s.emitCounted)
	if err != nil {
		return true, err
	}
	if streamRes.tooLarge {
		s.addTooLarge(display)
		return false, nil
	}
	return s.finishFile(readTimedOut || streamRes.timedOut, streamRes.limitReached)
}

func (s *grepScan) scanMultilineBuffer(path, display string, data []byte, readTimedOut bool, matchCtx context.Context) (bool, error) {
	decoded, _, _, decodeErr := textcodec.Decode(path, data)
	if decodeErr != nil {
		return s.skipRejected(path, decodeErr)
	}
	maxMatches := 0
	if s.limit > 0 {
		if maxMatches = s.limit - s.matched; maxMatches <= 0 {
			return s.finishFile(readTimedOut, true)
		}
	}
	matchCount, timedOut, err := grepMultilineStream(matchCtx, decoded, display, s.spec.re, maxMatches, s.emitCounted)
	if err != nil {
		return true, err
	}
	limitReached := false
	if s.limit > 0 && matchCount >= s.limit-s.matched {
		s.matched = s.limit
		limitReached = true
	} else {
		s.matched += matchCount
	}
	return s.finishFile(readTimedOut || timedOut, limitReached)
}

func (s *grepScan) emitCounted(record string) error {
	s.outcome.ResultCount++
	if s.emit != nil {
		return s.emit(record)
	}
	return nil
}

// contextReader bounds os.File reads by ctx, turning DeadlineExceeded into a clean EOF
// (preserving already-read bytes) and Canceled into an immediate error.
type contextReader struct {
	ctx      context.Context
	r        io.Reader
	timedOut bool
	canceled bool
	readErr  error
}

func (c *contextReader) Read(p []byte) (int, error) {
	if err := c.ctx.Err(); err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			c.timedOut = true
			return 0, io.EOF
		}
		c.canceled = true
		return 0, err
	}
	n, err := c.r.Read(p)
	if err != nil && !errors.Is(err, io.EOF) {
		c.readErr = err
	}
	return n, err
}

// stopAtContext ends the scan because the caller's context ended before the next file was read.
func (s *grepScan) stopAtContext(ctxErr error) (bool, error) {
	if errors.Is(ctxErr, context.DeadlineExceeded) {
		s.markTimedOut()
		return true, nil
	}
	return true, ctxErr
}

// fileAndDisplay returns the file to read and the path reported for it.
func (s *grepScan) fileAndDisplay(rel string) (path, display string) {
	if s.directFile {
		return s.root, filepath.ToSlash(s.root)
	}
	return filepath.Join(s.root, filepath.FromSlash(rel)), filepath.ToSlash(rel)
}

// skipRejected records a file the codec refused; a direct path reports the failure.
func (s *grepScan) skipRejected(path string, decodeErr error) (bool, error) {
	if s.directFile {
		return true, &RejectedError{Path: path, Err: decodeErr}
	}
	// Directory searches report every codec rejection, grouped by reason.
	if errors.Is(decodeErr, textcodec.ErrBinary) {
		s.outcome.BinaryCount++
		return false, nil
	}
	var tooLarge *textcodec.TooLargeError
	if errors.As(decodeErr, &tooLarge) {
		s.addTooLarge(filepath.ToSlash(path))
		return false, nil
	}
	addBoundedPath(&s.outcome.Rejected, &s.outcome.RejectedCount, filepath.ToSlash(path), pathLess)
	return false, nil
}

func (s *grepScan) addSkipped(path string) {
	addBoundedPath(&s.outcome.Skipped, &s.outcome.SkippedCount, path, pathLess)
}

func (s *grepScan) addTooLarge(path string) {
	addBoundedPath(&s.outcome.TooLarge, &s.outcome.TooLargeCount, path, pathLess)
}

// finishFile reports whether the scan must stop once a file has been scanned.
func (s *grepScan) finishFile(readTimedOut, limitReached bool) (bool, error) {
	if errors.Is(s.ctx.Err(), context.Canceled) {
		return true, context.Canceled
	}
	if readTimedOut || errors.Is(s.ctx.Err(), context.DeadlineExceeded) {
		s.markTimedOut()
		return true, nil
	}
	if limitReached {
		s.outcome.LimitReached = true
		if s.outcome.StopReason == "" {
			s.outcome.StopReason = "LIMIT"
		}
		return true, nil
	}
	return !s.spec.multiline && s.limit > 0 && s.outcome.ResultCount >= s.limit, nil
}

func (s *grepScan) markTimedOut() {
	s.outcome.Incomplete = true
	s.outcome.StopReason = "TIMED_OUT"
}
