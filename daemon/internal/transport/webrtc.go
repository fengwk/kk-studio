package transport

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/pion/webrtc/v4"
)

const (
	webRTCLabel          = "kk-studio-mux"
	webRTCRecordLimit    = 2 + 65535
	webRTCBufferedAmount = 256 * 1024
)

// webRTCCarrier moves already framed records. It has no authority to admit a
// Noise session: the caller must supply the same peer and AUTH checks as relay.
// Like other Mux carriers it has one reader and one writer, with concurrent Close.
type webRTCCarrier struct {
	peer           *webrtc.PeerConnection
	input          *io.PipeReader
	incoming       *io.PipeWriter
	opened         chan *webrtc.DataChannel
	drain          chan struct{}
	done           chan struct{}
	closed         chan struct{}
	closeOnce      sync.Once
	channel        atomic.Pointer[webrtc.DataChannel] // published before handoff to Mux
	maxMessageSize int
}

func newWebRTCCarrier(stunURLs []string, receiveLimit uint32) (*webRTCCarrier, error) {
	var settings webrtc.SettingEngine
	settings.SetSCTPMaxMessageSize(receiveLimit)
	var config webrtc.Configuration
	if len(stunURLs) != 0 {
		config.ICEServers = []webrtc.ICEServer{{URLs: stunURLs}}
	}
	peer, err := webrtc.NewAPI(webrtc.WithSettingEngine(settings)).NewPeerConnection(config)
	if err != nil {
		return nil, err
	}
	input, incoming := io.Pipe()
	c := &webRTCCarrier{
		peer: peer, input: input, incoming: incoming,
		opened: make(chan *webrtc.DataChannel, 1), drain: make(chan struct{}, 1), done: make(chan struct{}), closed: make(chan struct{}),
	}
	peer.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateClosed {
			_ = c.Close()
		}
	})
	return c, nil
}

func (c *webRTCCarrier) bind(channel *webrtc.DataChannel) {
	channel.OnError(func(error) { _ = c.Close() })
	channel.OnClose(func() { _ = c.Close() })
	channel.SetBufferedAmountLowThreshold(webRTCBufferedAmount)
	channel.OnBufferedAmountLow(func() {
		select {
		case c.drain <- struct{}{}:
		default:
		}
	})
	channel.OnMessage(func(message webrtc.DataChannelMessage) {
		if message.IsString {
			go c.Close()
			return
		}
		// Backpressure the SCTP reader instead of retaining an unbounded queue.
		_, _ = c.incoming.Write(message.Data)
	})
	channel.OnOpen(func() { c.opened <- channel })
}

func (c *webRTCCarrier) waitOpen(ctx context.Context) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-c.done:
		return net.ErrClosed
	case channel := <-c.opened:
		c.channel.Store(channel)
	}
	c.maxMessageSize = int(min(c.peer.SCTP().GetCapabilities().MaxMessageSize, webRTCRecordLimit))
	if c.maxMessageSize < 98 { // two-byte prefix plus the first IK handshake message
		return errors.New("WebRTC message size cannot carry a Noise handshake")
	}
	return ctx.Err()
}

// localDescription gathers candidates into SDP; no application data is sent
// during signaling. The setup deadline also bounds ICE gathering.
func (c *webRTCCarrier) localDescription(ctx context.Context, description webrtc.SessionDescription) (string, error) {
	gathered := webrtc.GatheringCompletePromise(c.peer)
	if err := c.peer.SetLocalDescription(description); err != nil {
		return "", err
	}
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case <-c.done:
		return "", net.ErrClosed
	case <-gathered:
		return c.peer.LocalDescription().SDP, nil
	}
}

// offerWebRTC returns an open carrier or an error before beginning Noise. Only
// the caller can choose a fallback; no OPENs or AUTHs are sent here.
func offerWebRTC(ctx context.Context, stunURLs []string, exchange func(context.Context, string) (string, error)) (*webRTCCarrier, error) {
	c, err := newWebRTCCarrier(stunURLs, webRTCRecordLimit)
	if err != nil {
		return nil, err
	}
	if err = c.offer(ctx, exchange); err != nil {
		_ = c.Close()
		return nil, err
	}
	return c, nil
}

func (c *webRTCCarrier) offer(ctx context.Context, exchange func(context.Context, string) (string, error)) error {
	channel, err := c.peer.CreateDataChannel(webRTCLabel, nil) // defaults to reliable and ordered
	if err != nil {
		return err
	}
	c.bind(channel)
	offer, err := c.peer.CreateOffer(nil)
	if err != nil {
		return err
	}
	sdp, err := c.localDescription(ctx, offer)
	if err != nil {
		return err
	}
	answer, err := exchange(ctx, sdp)
	if err != nil {
		return err
	}
	if err := c.peer.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answer}); err != nil {
		return err
	}
	return c.waitOpen(ctx)
}

func answerWebRTC(ctx context.Context, stunURLs []string, offer string, sendAnswer func(string) error) (*webRTCCarrier, error) {
	c, err := newWebRTCCarrier(stunURLs, webRTCRecordLimit)
	if err != nil {
		return nil, err
	}
	if err = c.answer(ctx, offer, sendAnswer); err != nil {
		_ = c.Close()
		return nil, err
	}
	return c, nil
}

func (c *webRTCCarrier) answer(ctx context.Context, offer string, sendAnswer func(string) error) error {
	var channelOnce sync.Once
	c.peer.OnDataChannel(func(channel *webrtc.DataChannel) {
		if channel.Label() != webRTCLabel || !channel.Ordered() || channel.MaxRetransmits() != nil || channel.MaxPacketLifeTime() != nil {
			_ = channel.Close()
			return
		}
		accepted := false
		channelOnce.Do(func() {
			c.bind(channel)
			accepted = true
		})
		if !accepted {
			_ = channel.Close()
		}
	})
	if err := c.peer.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}); err != nil {
		return err
	}
	answer, err := c.peer.CreateAnswer(nil)
	if err != nil {
		return err
	}
	sdp, err := c.localDescription(ctx, answer)
	if err != nil {
		return err
	}
	if err := sendAnswer(sdp); err != nil {
		return err
	}
	return c.waitOpen(ctx)
}

func (c *webRTCCarrier) Read(p []byte) (int, error) { return c.input.Read(p) }

func (c *webRTCCarrier) Write(record []byte) (int, error) {
	if len(record) > c.maxMessageSize || len(record) < 3 || int(binary.BigEndian.Uint16(record))+2 != len(record) {
		return 0, errors.New("invalid WebRTC record size")
	}
	channel := c.channel.Load()
	for channel.BufferedAmount() > webRTCBufferedAmount {
		select {
		case <-c.drain:
		case <-c.done:
			return 0, net.ErrClosed
		}
	}
	select {
	case <-c.done:
		return 0, net.ErrClosed
	default:
	}
	if err := channel.Send(record); err != nil {
		return 0, err
	}
	return len(record), nil
}

func (c *webRTCCarrier) Close() error {
	var err error
	c.closeOnce.Do(func() {
		defer close(c.closed)
		close(c.done)
		_ = c.input.Close()
		_ = c.incoming.Close()
		// Pion's PeerConnection.Close discards pending SCTP output. Give a
		// queued terminal record (such as GOAWAY) a bounded chance to leave.
		if channel := c.channel.Load(); channel != nil && channel.ReadyState() == webrtc.DataChannelStateOpen {
			channel.SetBufferedAmountLowThreshold(0)
			timer := time.NewTimer(time.Second)
		drain:
			for channel.BufferedAmount() != 0 {
				select {
				case <-c.drain:
				case <-timer.C:
					break drain
				}
			}
			timer.Stop()
		}
		err = c.peer.Close()
	})
	return err
}
