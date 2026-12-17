//go:build !unix

package coding

import "os"

const agentReadFlags = os.O_RDONLY
