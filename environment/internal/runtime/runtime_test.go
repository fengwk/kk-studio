package runtime

import (
	"testing"

	"go.uber.org/goleak"
)

const testEnvironmentID int64 = 9007199254740993
const testDeploymentID = "123e4567-e89b-42d3-a456-426614174000"

func TestMain(m *testing.M) {
	goleak.VerifyTestMain(m)
}
