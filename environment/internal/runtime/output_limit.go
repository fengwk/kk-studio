package runtime

import (
	"fmt"
	"math/big"
	"strings"
)

const (
	bytesPerMiB    int64 = 1 << 20
	maxSignedInt64 int64 = 1<<63 - 1
)

func toolOutputExceededMessage(actualBytes, limitBytes int64) string {
	return fmt.Sprintf("Tool output is %s MiB, which exceeds the tool output size limit of %s MiB. The tool ran but its output was discarded; side effects may have occurred. Request a smaller result, for example a narrower read range or filtered command output, or ask the user to raise the limit in system settings.", formatActualMiB(actualBytes, limitBytes), formatMiB(limitBytes, 7))
}

func isToolOutputExceededMessage(message string) bool {
	return strings.HasPrefix(message, "Tool output is ") && strings.Contains(message, "exceeds the tool output size limit of ")
}

func formatMiB(size int64, decimals int) string {
	value := big.NewRat(size, bytesPerMiB).FloatString(decimals)
	return strings.TrimRight(strings.TrimRight(value, "0"), ".")
}

func formatActualMiB(actualBytes, limitBytes int64) string {
	// Six decimals for the actual size and seven for a fractional limit
	// keep the combined rounding error below one byte.
	if limitBytes%bytesPerMiB == 0 {
		limit := formatMiB(limitBytes, 1)
		for decimals := 1; decimals < 6; decimals++ {
			if actual := formatMiB(actualBytes, decimals); actual != limit {
				return actual
			}
		}
	}
	return formatMiB(actualBytes, 6)
}
