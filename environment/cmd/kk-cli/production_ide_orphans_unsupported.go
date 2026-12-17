//go:build !linux && !darwin && !windows

package main

import "os"

func openIDEViewsNoFollow(string) *os.File { return nil }
func isPlainIDEFile(os.FileInfo) bool      { return false }
