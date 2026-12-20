//go:build !unix

package skillset

import "os"

const readFlags = os.O_RDONLY
