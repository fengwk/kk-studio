package main

import (
	"os"
	"testing"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

func TestMain(m *testing.M) {
	if code, handled := runInternalCommand(os.Args[1:]); handled {
		os.Exit(code)
	}
	os.Exit(m.Run())
}

const e2eEnvironmentID = "123e4567-e89b-42d3-a456-426614174000"

func imageTier(value protocol.ImageInputTier) *protocol.ImageInputTier { return &value }
