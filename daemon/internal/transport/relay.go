package transport

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"sync"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/uuid"
	"github.com/flynn/noise"
)

const (
	relayPriority      = 1
	targetClockSkew    = 10 * time.Second
	targetEvidenceTail = 30 * time.Second
)

// RelayTicket is the issued one-use credential and independently pinned target identity.
// Ticket is the unpadded base64url encoding of the 32-byte inner AUTH secret.
type RelayTicket struct {
	TicketRef           string
	Ticket              string
	TargetEnvironmentID string
	TargetInstanceID    string
	TargetGeneration    string
	TargetPublicKey     string
}

type relayOpen struct {
	TicketRef           string `json:"ticketRef"`
	TargetEnvironmentID string `json:"targetEnvironmentId"`
	RTC                 bool   `json:"rtc,omitempty"`
}

type relayRequest struct {
	TicketRef string          `json:"ticketRef"`
	SourceKey string          `json:"sourceKey"`
	Target    relayTarget     `json:"target"`
	Operation string          `json:"operation"`
	ExpiresAt int64           `json:"expiresAt"`
	File      *relayFile      `json:"file"`
	ExecGrant *relayExecGrant `json:"execGrant"`
	CopyGrant *copyGrant      `json:"copyGrant"`
	StunURLs  []string        `json:"stunUrls"`
}

type relayExecGrant struct {
	ExecutionID string `json:"executionId"`
	TurnID      string `json:"turnId"`
	OperationID string `json:"operationId"`
	Workdir     string `json:"workdir"`
	StartBefore int64  `json:"startBefore"`
}

func (g *relayExecGrant) valid() bool {
	return g != nil && uuid.Canonical(g.ExecutionID) && uuid.Canonical(g.TurnID) &&
		uuid.Canonical(g.OperationID) && g.Workdir != "" && g.StartBefore > 0
}

type relayTarget struct {
	EnvironmentID string `json:"environmentId"`
	InstanceID    string `json:"instanceId"`
	Generation    string `json:"generation"`
	PublicKey     string `json:"publicKey"`
}

type relayReplayCache struct {
	sync.Mutex
	refs map[string]int64
}

var acceptedRelayTickets relayReplayCache

// OpenRelay opens a Studio-routed relay. Only the Studio's explicit pre-ACK
// relocation refusal permits a second OPEN, with a newly authorized ticket.
func (c *ControlConnection) OpenRelay(ctx context.Context, ticket RelayTicket, operation string, relocate func(context.Context, string) (RelayTicket, error)) (*mux.Session, error) {
	session, relocated, err := c.openRelay(ctx, ticket, operation)
	if !relocated || relocate == nil || ctx.Err() != nil {
		return session, err
	}
	fresh, err := relocate(ctx, ticket.TicketRef)
	if err != nil {
		return nil, err
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if fresh.TargetEnvironmentID != ticket.TargetEnvironmentID || fresh.TicketRef == ticket.TicketRef {
		return nil, errors.New("invalid replacement relay ticket")
	}
	session, _, err = c.openRelay(ctx, fresh, operation)
	return session, err
}

func (c *ControlConnection) openRelay(ctx context.Context, ticket RelayTicket, operation string) (*mux.Session, bool, error) {
	if operation != "FILE" && operation != "EXEC" {
		return nil, false, errors.New("invalid relay operation")
	}
	if !validTicketRef(ticket.TicketRef) || !uuid.Canonical(ticket.TargetEnvironmentID) ||
		!uuid.Canonical(ticket.TargetInstanceID) || !uuid.Canonical(ticket.TargetGeneration) {
		return nil, false, errors.New("invalid relay ticket target")
	}
	secret, err := base64.RawURLEncoding.Strict().DecodeString(ticket.Ticket)
	if err != nil || len(secret) != 32 || base64.RawURLEncoding.EncodeToString(secret) != ticket.Ticket {
		return nil, false, errors.New("invalid relay ticket secret")
	}
	if !digestMatches(ticket.TicketRef, secret) {
		return nil, false, errors.New("relay ticket reference does not match secret")
	}
	peerKey, err := decodeRelayKey(ticket.TargetPublicKey)
	if err != nil {
		return nil, false, errors.New("invalid pinned relay target key")
	}
	params, err := json.Marshal(relayOpen{TicketRef: ticket.TicketRef, TargetEnvironmentID: ticket.TargetEnvironmentID, RTC: c.control != nil})
	if err != nil {
		return nil, false, err
	}
	outer, err := c.session.OpenStream(ctx, "relay", params, relayPriority)
	if err != nil {
		return nil, false, err
	}
	stop := context.AfterFunc(ctx, func() { _ = outer.Reset(mux.Cancel) })
	defer stop()
	ack, err := outer.WaitOpen(ctx)
	if err != nil {
		_ = outer.Reset(mux.Cancel)
		var refusal *mux.Error
		return nil, errors.As(err, &refusal) && refusal.Code == mux.RefusedStream && refusal.Reason == "TARGET_RELOCATED", err
	}
	localKey, err := processNoiseKey()
	if err != nil {
		_ = outer.Reset(mux.InternalError)
		return nil, false, err
	}
	var carrier io.ReadWriteCloser = outer
	config := mux.Config{Noise: &mux.NoiseConfig{StaticKey: localKey, PeerStatic: peerKey}, AuthPayload: secret}
	if len(ack) != 0 {
		var setup struct {
			StunURLs []string `json:"stunUrls"`
		}
		if c.control == nil || json.Unmarshal(ack, &setup) != nil || setup.StunURLs == nil || len(setup.StunURLs) > 16 {
			_ = outer.Reset(mux.ProtocolError)
			return nil, false, errors.New("invalid relay RTC setup")
		}
		direct, err := c.selectRTC(ctx, outer, ticket.TicketRef, setup.StunURLs)
		if err != nil {
			return nil, false, err
		}
		if direct != nil {
			carrier = direct
			config.MaxRecordSize = direct.maxMessageSize
		}
	}
	session, err := mux.Dial(ctx, carrier, config)
	return session, false, err
}

func serveRelay(ctx context.Context, stream *mux.Stream, localKey noise.DHKey, environmentID, instanceID, generation string, serveFile func(context.Context, *mux.Stream, relayRequest), control *ControlConnection) {
	var request relayRequest
	params := stream.Params()
	if stream.Type() != "relay" || stream.Priority() != relayPriority || len(params) == 0 || len(params) > 16*1024 ||
		json.Unmarshal(params, &request) != nil {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	scoped := request.ExecGrant != nil || request.CopyGrant != nil
	now := time.Now()
	if !relayTicketTimeValid(request.ExpiresAt, scoped, now) {
		if scoped {
			log.Printf("relay target admission rejected reason=clock_skew skew_ms=%d", boundedSkewMillis(now.Sub(time.UnixMilli(request.ExpiresAt))))
		}
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	if !validTicketRef(request.TicketRef) ||
		!uuid.Canonical(request.Target.EnvironmentID) || !uuid.Canonical(request.Target.InstanceID) ||
		!uuid.Canonical(request.Target.Generation) || request.Target.EnvironmentID != environmentID ||
		request.Target.InstanceID != instanceID || request.Target.Generation != generation ||
		request.Operation != "FILE" && request.Operation != "EXEC" ||
		request.Operation == "EXEC" && (request.File != nil || request.CopyGrant != nil || !request.ExecGrant.valid()) ||
		request.Operation == "FILE" && (request.ExecGrant != nil || request.File != nil && request.CopyGrant != nil || request.CopyGrant != nil && !request.CopyGrant.valid()) {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	localPublic := base64.RawURLEncoding.EncodeToString(localKey.Public)
	if request.Target.PublicKey != localPublic {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	sourceKey, err := decodeRelayKey(request.SourceKey)
	if err != nil {
		_ = stream.Reset(mux.Unauthorized)
		return
	}
	stop := context.AfterFunc(ctx, func() { _ = stream.Close() })
	defer stop()
	var carrier io.ReadWriteCloser = stream
	var limit int
	if request.StunURLs != nil {
		if control == nil || len(request.StunURLs) > 16 {
			_ = stream.Reset(mux.Unauthorized)
			return
		}
		direct, err := control.acceptRTC(ctx, stream, request)
		if err != nil {
			_ = stream.Reset(mux.Cancel)
			return
		}
		if direct != nil {
			defer direct.Close()
			carrier = direct
			limit = direct.maxMessageSize
		}
	} else if err := stream.Accept(nil); err != nil {
		return
	}
	inner, err := mux.Accept(ctx, carrier, mux.Config{
		MaxRecordSize: limit,
		Noise:         &mux.NoiseConfig{StaticKey: localKey},
		Authenticate: func(_ context.Context, peer, payload []byte) ([]byte, error) {
			if len(peer) != 32 || subtle.ConstantTimeCompare(peer, sourceKey) != 1 || len(payload) != 32 ||
				!digestMatches(request.TicketRef, payload) {
				return nil, errors.New("relay authentication rejected")
			}
			now := time.Now()
			if !relayTicketTimeValid(request.ExpiresAt, scoped, now) {
				if scoped {
					log.Printf("relay target AUTH rejected reason=clock_skew skew_ms=%d", boundedSkewMillis(now.Sub(time.UnixMilli(request.ExpiresAt))))
				}
				return nil, errors.New("relay authentication rejected")
			}
			if !consumeRelayTicketScopedAt(request.TicketRef, request.ExpiresAt, scoped, now) {
				return nil, errors.New("relay authentication rejected")
			}
			return nil, nil
		},
	})
	if err != nil {
		return
	}
	defer inner.Close()
	var innerCtx context.Context
	var cancel context.CancelFunc
	if request.CopyGrant != nil {
		// Keep the original admission deadline across replacement tickets. The
		// carrier cannot admit or finish a copy after its fixed execution window.
		carrierDeadline := copyCarrierDeadline(request.ExpiresAt)
		innerCtx, cancel = context.WithDeadline(ctx, carrierDeadline.Add(targetEvidenceTail))
	} else {
		innerCtx, cancel = context.WithCancel(ctx)
	}
	defer cancel()
	for {
		innerStream, err := inner.AcceptStream(innerCtx)
		if err != nil {
			return
		}
		if request.Operation == "FILE" && innerStream.Type() == "file" {
			go serveFile(innerCtx, innerStream, request)
		} else if request.Operation == "EXEC" && innerStream.Type() == "exec" && control != nil && control.exec != nil {
			g := request.ExecGrant
			go control.exec.serve(innerCtx, innerStream, execGrant{
				executionID: g.ExecutionID, turnID: g.TurnID, operationID: g.OperationID,
				workdir: g.Workdir, startBefore: time.UnixMilli(g.StartBefore),
			})
		} else {
			_ = innerStream.Reset(mux.Unauthorized)
		}
	}
}

func validTicketRef(ref string) bool {
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(ref)
	return err == nil && len(decoded) == sha256.Size && base64.RawURLEncoding.EncodeToString(decoded) == ref
}

func digestMatches(ref string, secret []byte) bool {
	digest := sha256.Sum256(secret)
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(ref)
	return err == nil && len(decoded) == len(digest) && subtle.ConstantTimeCompare(decoded, digest[:]) == 1
}

func decodeRelayKey(encoded string) ([]byte, error) {
	key, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
	if err != nil || len(key) != 32 || base64.RawURLEncoding.EncodeToString(key) != encoded {
		return nil, errors.New("invalid relay public key")
	}
	return key, nil
}

func relayTicketTimeValid(expiresAt int64, scoped bool, now time.Time) bool {
	return now.Before(relayTicketDeadline(expiresAt, scoped))
}

func relayTicketDeadline(expiresAt int64, scoped bool) time.Time {
	deadline := time.UnixMilli(expiresAt)
	if scoped {
		return deadline.Add(targetClockSkew)
	}
	return deadline
}

func consumeRelayTicketScopedAt(ref string, expiresAt int64, scoped bool, now time.Time) bool {
	deadline := relayTicketDeadline(expiresAt, scoped)
	nowMillis := now.UnixMilli()
	acceptedRelayTickets.Lock()
	defer acceptedRelayTickets.Unlock()
	if acceptedRelayTickets.refs == nil {
		acceptedRelayTickets.refs = make(map[string]int64)
	}
	for existing, expiry := range acceptedRelayTickets.refs {
		if expiry <= nowMillis {
			delete(acceptedRelayTickets.refs, existing)
		}
	}
	if !now.Before(deadline) || len(acceptedRelayTickets.refs) >= 4096 {
		return false
	}
	if _, exists := acceptedRelayTickets.refs[ref]; exists {
		return false
	}
	acceptedRelayTickets.refs[ref] = deadline.UnixMilli()
	return true
}
