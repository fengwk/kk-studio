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

	"github.com/pion/ice/v4"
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
	ended          context.Context // the peer has read everything and closed the channel too
	end            context.CancelFunc
	closeOnce      sync.Once
	closeErr       error
	channel        atomic.Pointer[webrtc.DataChannel] // published before handoff to Mux
	maxMessageSize int
}

func newWebRTCCarrierWithUDPMux(stunURLs []string, receiveLimit uint32, udpMux ice.UDPMux) (*webRTCCarrier, error) {
	var settings webrtc.SettingEngine
	settings.SetSCTPMaxMessageSize(receiveLimit)
	// Loopback host candidates let peers on the same machine establish a direct
	// connection even when the host's other interfaces are unavailable or filtered.
	settings.SetIncludeLoopbackCandidate(true)
	if udpMux != nil {
		settings.SetICEUDPMux(udpMux)
	}
	var config webrtc.Configuration
	if len(stunURLs) != 0 {
		config.ICEServers = []webrtc.ICEServer{{URLs: stunURLs}}
	}
	peer, err := webrtc.NewAPI(webrtc.WithSettingEngine(settings)).NewPeerConnection(config)
	if err != nil {
		return nil, err
	}
	input, incoming := io.Pipe()
	ended, end := context.WithCancel(context.Background())
	c := &webRTCCarrier{
		peer: peer, input: input, incoming: incoming, ended: ended, end: end,
		opened: make(chan *webrtc.DataChannel, 1), drain: make(chan struct{}, 1), done: make(chan struct{}), closed: make(chan struct{}),
	}
	peer.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateClosed {
			c.requestClose()
		}
	})
	return c, nil
}

func (c *webRTCCarrier) bind(channel *webrtc.DataChannel) {
	channel.OnError(func(error) { c.requestClose() })
	channel.OnClose(func() {
		// Every record has been handed over, but the last one may still be in use.
		_ = c.incoming.Close()
		c.end()
	})
	channel.SetBufferedAmountLowThreshold(webRTCBufferedAmount)
	channel.OnBufferedAmountLow(func() {
		select {
		case c.drain <- struct{}{}:
		default:
		}
	})
	channel.OnMessage(func(message webrtc.DataChannelMessage) {
		if message.IsString {
			c.requestClose()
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

// offerWebRTCWithUDPMux returns an open carrier or an error before beginning Noise. Only
// the caller can choose a fallback; no OPENs or AUTHs are sent here.
func offerWebRTCWithUDPMux(ctx context.Context, stunURLs []string, exchange func(context.Context, string) (string, error), udpMux ice.UDPMux) (*webRTCCarrier, error) {
	c, err := newWebRTCCarrierWithUDPMux(stunURLs, webRTCRecordLimit, udpMux)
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

func answerWebRTCWithUDPMux(ctx context.Context, stunURLs []string, offer string, sendAnswer func(string) error, udpMux ice.UDPMux) (*webRTCCarrier, error) {
	c, err := newWebRTCCarrierWithUDPMux(stunURLs, webRTCRecordLimit, udpMux)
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

// CloseWrite closes the channel after its queued records. The peer closes its own
// side once it has read them all, which cancels Context.
func (c *webRTCCarrier) CloseWrite() error {
	_ = c.input.Close() // incoming records must not block the peer's close
	return c.channel.Load().Close()
}

func (c *webRTCCarrier) Context() context.Context { return c.ended }

func (c *webRTCCarrier) Close() error {
	c.startClose(true)
	<-c.closed
	return c.closeErr
}

// Pion callbacks only signal forced shutdown. Waiting for PeerConnection.Close
// inside one of its callbacks can deadlock its callback dispatcher.
func (c *webRTCCarrier) requestClose() {
	c.startClose(false)
}

func (c *webRTCCarrier) startClose(drain bool) {
	c.closeOnce.Do(func() {
		close(c.done)
		go c.closeResources(drain)
	})
}

func (c *webRTCCarrier) closeResources(drain bool) {
	defer close(c.closed)
	defer c.end()
	_ = c.input.Close()
	_ = c.incoming.Close()
	if drain {
		// Mux may close the carrier immediately after queuing a terminal AUTH
		// rejection or GOAWAY. Let SCTP deliver queued records before closing it.
		if channel := c.channel.Load(); channel != nil && channel.ReadyState() == webrtc.DataChannelStateOpen {
			channel.SetBufferedAmountLowThreshold(0)
			timer := time.NewTimer(time.Second)
		draining:
			for channel.BufferedAmount() != 0 {
				select {
				case <-c.drain:
				case <-timer.C:
					break draining
				}
			}
			timer.Stop()
		}
	}
	c.closeErr = c.peer.Close()
}
