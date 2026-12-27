//go:build unix

package search

import "syscall"

const (
	searchOpenFlags = syscall.O_NONBLOCK | syscall.O_NOCTTY
	dirOpenFlags    = searchOpenFlags | syscall.O_DIRECTORY
)
