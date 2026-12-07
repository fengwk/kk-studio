package transport

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"testing"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

// Relay the actual control protobufs and use one admitted relay for carrier
// selection. Missing or invalid signaling must fall back before AUTH on that lease.
func TestRelayRTCSelectsOneNoiseCarrier(t *testing.T) {
	for _, test := range []struct {
		name          string
		dropOffer     bool
		corruptAnswer bool
	}{
		{name: "direct"},
		{name: "fallback after invalid answer", corruptAnswer: true},
		{name: "fallback when offer is unavailable", dropOffer: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			// Leave room for the production RTC offer timeout while bounding teardown.
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			sourceKey, err := processNoiseKey()
			if err != nil {
				t.Fatal(err)
			}
			targetKey, secret := relayTestKey(t), relayTestSecret(t)
			grant := relayTestRequest(sourceKey.Public, targetKey.Public, secret)
			grant.StunURLs = []string{}
			left, right := net.Pipe()
			sourceMux, studioMux := relayTestOuter(t, ctx, left, right)
			defer sourceMux.Close()
			defer studioMux.Close()
			targetControl := &ControlConnection{ctx: ctx, environmentID: grant.Target.EnvironmentID}
			sourceControl := &ControlConnection{ctx: ctx, session: sourceMux, environmentID: grant.Target.InstanceID}
			// Each fixture peer has a real control stream, distinct from the relay lease.
			offerDropped := make(chan struct{}, 1)
			for _, side := range []struct {
				from, to                 *ControlConnection
				dropOffer, corruptAnswer bool
			}{{sourceControl, targetControl, test.dropOffer, false}, {targetControl, sourceControl, false, test.corruptAnswer}} {
				client, studio := net.Pipe()
				out, in := relayTestOuter(t, ctx, client, studio)
				defer out.Close()
				defer in.Close()
				opened := make(chan *mux.Stream, 1)
				go func() {
					stream, err := in.AcceptStream(ctx)
					if err == nil && stream.Accept(nil) == nil {
						opened <- stream
					}
				}()
				side.from.control, err = out.OpenStream(ctx, "control", nil, 0)
				if err != nil {
					t.Fatal(err)
				}
				select {
				case stream := <-opened:
					go func() {
						b, err := protocol.ReadFrame(stream)
						if err != nil {
							return
						}
						e, err := protocol.UnmarshalEnvelope(b)
						if err == nil && e.GetRelayRtcSignal() != nil {
							signal := e.GetRelayRtcSignal()
							if side.dropOffer && signal.GetOffer() != "" {
								offerDropped <- struct{}{}
								return
							}
							if side.corruptAnswer {
								signal.Description = &protocol.RelayRtcSignal_Answer{Answer: "bad SDP"}
							}
							side.to.receiveRTC(signal)
						}
					}()
				case <-ctx.Done():
					t.Fatal(ctx.Err())
				}
			}
			// The fixture Studio uses one stream in each direction, as the router does.
			left, right = net.Pipe()
			targetMux, targetStudio := relayTestOuter(t, ctx, left, right)
			defer targetMux.Close()
			defer targetStudio.Close()
			targetDone := make(chan struct{})
			go func() {
				defer close(targetDone)
				if stream, err := targetMux.AcceptStream(ctx); err == nil {
					serveRelay(ctx, stream, targetKey, grant.Target.EnvironmentID, grant.Target.InstanceID,
						grant.Target.Generation, echoRelayFile, targetControl)
				}
			}()
			bridged := make(chan int64, 1)
			go func() {
				a, err := studioMux.AcceptStream(ctx)
				if err != nil {
					return
				}
				defer a.Close()
				parameters, _ := json.Marshal(grant)
				b, err := targetStudio.OpenStream(ctx, "relay", parameters, relayPriority)
				if err != nil {
					return
				}
				defer b.Close()
				if _, err := b.WaitOpen(ctx); err != nil || a.Accept([]byte(`{"stunUrls":[]}`)) != nil {
					return
				}
				go func() { _, _ = io.Copy(a, b) }()
				n, _ := io.Copy(b, a)
				bridged <- n
			}()
			inner, err := sourceControl.OpenRelay(ctx, RelayTicket{
				TicketRef: grant.TicketRef, Ticket: base64.RawURLEncoding.EncodeToString(secret),
				TargetEnvironmentID: grant.Target.EnvironmentID, TargetInstanceID: grant.Target.InstanceID,
				TargetGeneration: grant.Target.Generation, TargetPublicKey: grant.Target.PublicKey,
			}, "FILE", nil)
			if err != nil {
				t.Fatal(err)
			}
			defer inner.Close()
			stop := context.AfterFunc(ctx, func() { _ = inner.Close() })
			defer stop()
			stream, err := inner.OpenStream(ctx, "file", nil, 2)
			if err == nil {
				_, err = stream.WaitOpen(ctx)
			}
			if err != nil {
				t.Fatal(err)
			}
			const payload = "selected one Noise carrier"
			if _, err := io.WriteString(stream, payload); err != nil {
				t.Fatal(err)
			}
			if err := stream.CloseWrite(); err != nil {
				t.Fatal(err)
			}
			if echo, err := io.ReadAll(stream); err != nil || string(echo) != payload {
				t.Fatalf("echo failed: %s (%v)", echo, err)
			}
			_ = inner.Close()
			select {
			case n := <-bridged:
				if (!test.dropOffer && !test.corruptAnswer && n != 1) ||
					((test.dropOffer || test.corruptAnswer) && n <= 1) {
					t.Fatalf("unexpected bytes relayed: %d (dropOffer=%t, corruptAnswer=%t)",
						n, test.dropOffer, test.corruptAnswer)
				}
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			}
			select {
			case <-targetDone:
			case <-ctx.Done():
				t.Fatal(ctx.Err())
			}
			if test.dropOffer {
				select {
				case <-offerDropped:
				default:
					t.Fatal("RTC offer was not observed and dropped")
				}
			}
		})
	}
}
