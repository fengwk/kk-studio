package transport

import (
	"context"
	"errors"
	"io"
	"time"

	"github.com/fengwk/kk-studio/daemon/internal/mux"
	"github.com/fengwk/kk-studio/daemon/internal/protocol"
)

const rtcOfferTimeout = 5 * time.Second
const rtcSelectionTimeout = 12 * time.Second

func (c *ControlConnection) receiveRTC(signal *protocol.RelayRtcSignal) {
	if signal.GetOffer() != "" {
		if waiter, ok := c.rtcOffers.LoadAndDelete(signal.TicketRef); ok {
			waiter.(chan string) <- signal.GetOffer()
		}
	} else if waiter, ok := c.rtcAnswers.LoadAndDelete(signal.TicketRef); ok {
		waiter.(chan string) <- signal.GetAnswer()
	}
}

func (c *ControlConnection) sendRTC(ctx context.Context, signal *protocol.RelayRtcSignal) error {
	// Expiry must not reset the shared control stream. A write already in
	// progress belongs to the connection; late signals cannot select a carrier.
	wrote := make(chan error, 1)
	go func() {
		if ctx.Err() != nil {
			wrote <- ctx.Err()
			return
		}
		wrote <- c.SendManagement(c.ctx, &protocol.Envelope{
			EnvironmentId: &c.environmentID, MessageType: protocol.MessageType_RELAY_RTC_SIGNAL,
			Payload: &protocol.Envelope_RelayRtcSignal{RelayRtcSignal: signal},
		})
	}()
	select {
	case err := <-wrote:
		return err
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (c *ControlConnection) selectRTC(ctx context.Context, lease *mux.Stream, ref string, stunURLs []string) (*webRTCCarrier, error) {
	setup, cancel := context.WithTimeout(ctx, rtcOfferTimeout)
	defer cancel()
	direct, setupErr := offerWebRTC(setup, stunURLs, func(ctx context.Context, offer string) (string, error) {
		answer := make(chan string, 1)
		c.rtcAnswers.Store(ref, answer)
		defer c.rtcAnswers.Delete(ref)
		if err := c.sendRTC(ctx, &protocol.RelayRtcSignal{TicketRef: ref, Description: &protocol.RelayRtcSignal_Offer{Offer: offer}}); err != nil {
			return "", err
		}
		select {
		case <-ctx.Done():
			return "", ctx.Err()
		case <-c.ctx.Done():
			return "", c.ctx.Err()
		case sdp := <-answer:
			return sdp, nil
		}
	})
	selection := byte(0)
	if setupErr == nil {
		selection = 1
	}
	if _, err := lease.Write([]byte{selection}); err != nil {
		if direct != nil {
			_ = direct.Close()
		}
		_ = lease.Close()
		return nil, err
	}
	if direct != nil {
		direct.watchLease(lease)
	}
	return direct, nil
}

func (c *ControlConnection) acceptRTC(ctx context.Context, lease *mux.Stream, request relayRequest) (*webRTCCarrier, error) {
	setup, cancel := context.WithTimeout(ctx, rtcSelectionTimeout)
	defer cancel()
	offer := make(chan string, 1)
	if _, exists := c.rtcOffers.LoadOrStore(request.TicketRef, offer); exists {
		return nil, errors.New("RTC offer already registered")
	}
	defer c.rtcOffers.CompareAndDelete(request.TicketRef, offer)
	if err := lease.Accept(nil); err != nil {
		return nil, err
	}
	carrier := make(chan *webRTCCarrier)
	go func() {
		defer close(carrier)
		select {
		case <-setup.Done():
			return
		case sdp := <-offer:
			direct, err := answerWebRTC(setup, request.StunURLs, sdp, func(answer string) error {
				return c.sendRTC(setup, &protocol.RelayRtcSignal{TicketRef: request.TicketRef,
					Description: &protocol.RelayRtcSignal_Answer{Answer: answer}})
			})
			if err == nil {
				select {
				case carrier <- direct:
				case <-setup.Done():
					_ = direct.Close()
				}
			}
		}
	}()
	stop := context.AfterFunc(setup, func() { _ = lease.Reset(mux.Timeout) })
	var selection [1]byte
	_, err := io.ReadFull(lease, selection[:])
	stop()
	if err != nil {
		return nil, err
	}
	switch selection[0] {
	case 0:
		return nil, nil
	case 1:
		select {
		case <-setup.Done():
			return nil, setup.Err()
		case direct := <-carrier:
			if direct == nil {
				return nil, errors.New("selected RTC carrier did not establish")
			}
			direct.watchLease(lease)
			return direct, nil
		}
	default:
		return nil, errors.New("invalid relay carrier selection")
	}
}

// The outer relay remains open as the authorization lease. It never carries
// direct session DATA and is closed by Studio on revocation or route change.
func (c *webRTCCarrier) watchLease(lease *mux.Stream) {
	ended := make(chan struct{})
	go func() {
		var unexpected [1]byte
		_, _ = lease.Read(unexpected[:])
		close(ended)
	}()
	go func() {
		select {
		case <-ended:
			_ = c.Close()
		case <-c.closed:
		}
		_ = lease.Close()
	}()
}
