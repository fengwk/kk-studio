// Package id parses the canonical decimal representation of KK entity IDs.
package id

import (
	"errors"
	"strconv"
)

// Parse accepts only canonical positive decimal int64 IDs.
func Parse(value string) (int64, error) {
	if len(value) == 0 || len(value) > 19 || value[0] < '1' || value[0] > '9' {
		return 0, errors.New("expected a positive decimal int64 ID")
	}
	for i := 1; i < len(value); i++ {
		if value[i] < '0' || value[i] > '9' {
			return 0, errors.New("expected a positive decimal int64 ID")
		}
	}
	n, err := strconv.ParseInt(value, 10, 64)
	if err != nil {
		return 0, errors.New("expected a positive decimal int64 ID")
	}
	return n, nil
}

// Valid reports whether value is a canonical positive decimal int64 ID.
func Valid(value string) bool {
	_, err := Parse(value)
	return err == nil
}
