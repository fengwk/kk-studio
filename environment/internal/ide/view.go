package ide

import (
	"context"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/environment/internal/protocol"
)

type viewRecord struct {
	viewID                string
	browserSession        string
	actorID               int64
	chatSpaceID           int64
	bindingReleased       bool
	bindingReleasePending bool
	accessRevoking        bool
	revokedFromEpoch      int64
	pendingEventNode      string
	pendingConnection     string
	eventNode             string
	connectionID          string
	claimID               string
	bindingEpoch          int64
	bindingPending        bool
	directory             string
	workspacePath         string
	state                 viewState
	cleanupFailed         bool
	releaseDeferred       bool
	createdAt             time.Time
	lastProofAt           time.Time
	hasProof              bool
	bindingExpiresAt      time.Time
	expiresAt             time.Time
	expiryTimer           IdeTimer
	documentExpiryTimer   IdeTimer
	expiryGeneration      uint64
	streams               map[*activeIdeStream]struct{}
	forceAllowed          bool
	nativeCloseCancel     context.CancelCauseFunc
	sessionGeneration     uint64

	// Cleanup progress is serialized by the view key lock.
	closeAuthorized   bool
	nativeClosed      bool
	recoveryConfirmed bool
}

type activeIdeStream struct {
	viewID    string
	epoch     int64
	documents bool
	cancel    context.CancelFunc
	release   func()
	done      chan struct{}
	once      sync.Once
}

type claimRecord struct {
	shape  string
	viewID string
	epoch  int64
}

type parsedOpen struct {
	viewID, browserSession, eventNode, connectionID, claimID string
	actorID                                                  int64
	chatSpaceID                                              int64
	mode                                                     protocol.IdeOpenMode
	directory                                                string
	hasDirectory                                             bool
	expectedEpoch                                            int64
}
