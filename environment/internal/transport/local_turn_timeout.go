package transport

import (
	"encoding/json"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

const (
	localTurnDefaultTimeout = 65 * time.Second
	skillsReadTimeout       = 30 * time.Second
	skillsWriteTimeout      = 120 * time.Second
)

// localTurnControlTimeout bounds request handling on the Daemon side. Skills
// writes match the manager's 120s budget; reads and previews use 30s. The
// request is never replayed after a timeout or disconnect.
func localTurnControlTimeout(q *p.LocalTurnControl) time.Duration {
	if request := q.GetSkills(); request != nil {
		var payload struct {
			Action string `json:"action"`
		}
		if json.Unmarshal([]byte(request.GetRequestJson()), &payload) == nil {
			switch payload.Action {
			case "add", "update", "remove":
				return skillsWriteTimeout
			}
		}
		return skillsReadTimeout
	}
	return localTurnDefaultTimeout
}
