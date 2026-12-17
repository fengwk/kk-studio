package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"image/png"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/coder/websocket"
	"github.com/fengwk/kk-studio/environment/internal/coding"
	"github.com/fengwk/kk-studio/environment/internal/runtime"
	"github.com/pion/ice/v4"
	"github.com/pion/logging"
	"github.com/pion/sdp/v3"
	"github.com/pion/webrtc/v4"
	"golang.org/x/sys/unix"
)

const (
	originalDir   = "/tmp/work/.kk-studio/temp/probe-env/probe-entry"
	originalPath  = originalDir + "/synthetic.png"
	inputWidth    = 2560
	inputHeight   = 1440
	maxUpload     = 1 << 20
	maxChunk      = 16384
	maxOffer      = 32 << 10
	fileTimeout   = 8 * time.Second
	gatherTimeout = 5 * time.Second
	peerTimeout   = 45 * time.Second
)

var errInvalidPNG = errors.New("expected a valid 2560x1440 PNG")

type receipt struct {
	Transport string `json:"transport"`
	Bytes     int    `json:"bytes"`
	SHA256    string `json:"sha256"`
}

type readReport struct {
	StagingAbsent  bool   `json:"stagingAbsent"`
	OriginalWidth  int    `json:"originalWidth"`
	OriginalHeight int    `json:"originalHeight"`
	ReadWidth      int    `json:"readWidth"`
	ReadHeight     int    `json:"readHeight"`
	SHA256After    string `json:"sha256After"`
	ReadBytes      int    `json:"readBytes"`
	ReadSHA256     string `json:"readSha256"`
}

type server struct {
	keyHash [sha256.Size]byte
	read    runtime.CapabilityExecutor
	files   chan struct{} // Serialize publication and the fs.read/hash snapshot.
	peers   chan struct{} // One live peer (including negotiation or teardown).
	rtc     *webrtc.API
	ip      netip.Addr
	port    int
}

func main() {
	ip, err := netip.ParseAddr(os.Getenv("PROBE_IP"))
	if err != nil || !ip.Is4() || !ip.IsPrivate() {
		log.Fatal("PROBE_IP must be the isolated Docker bridge IPv4 address")
	}
	key := os.Getenv("PROBE_KEY")
	if strings.TrimSpace(key) == "" {
		log.Fatal("PROBE_KEY is required")
	}
	s := &server{
		keyHash: sha256.Sum256([]byte(key)),
		read:    coding.Provider{}.Capabilities()["fs.read"],
		files:   make(chan struct{}, 1),
		peers:   make(chan struct{}, 1),
	}
	udpMux := s.configureRTC(ip)
	if udpMux == nil {
		log.Print("RTC unavailable; HTTP upload and read remain enabled")
	}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; connect-src 'self' ws://localhost:8080 ws://"+ip.String()+":8080; frame-ancestors 'self'")
		_, _ = io.WriteString(w, "<!doctype html><html><body>kk-lan-probe</body></html>")
	})
	mux.Handle("GET /hash/", http.StripPrefix("/hash/", http.FileServer(http.Dir("/work/node_modules/@noble/hashes"))))
	mux.HandleFunc("GET /sw.js", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		_, _ = io.WriteString(w, "self.addEventListener('install', () => self.skipWaiting()); self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));")
	})
	mux.HandleFunc("GET /ws", serveWS)
	mux.HandleFunc("POST /offer", s.authorized(s.offer))
	mux.HandleFunc("POST /upload", s.authorized(s.upload))
	mux.HandleFunc("GET /read", s.authorized(s.readPublished))
	httpServer := http.Server{
		Addr: net.JoinHostPort(ip.String(), "8080"),
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Cache-Control", "no-store")
			w.Header().Set("X-Content-Type-Options", "nosniff")
			mux.ServeHTTP(w, r)
		}),
		ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      20 * time.Second,
		IdleTimeout:       15 * time.Second,
		MaxHeaderBytes:    8 << 10,
		ErrorLog:          log.New(io.Discard, "", 0),
	}
	_ = httpServer.ListenAndServe()
	if udpMux != nil {
		_ = udpMux.Close()
	}
	log.Fatal("HTTP listener stopped")
}

func sameOrigin(r *http.Request) bool {
	origins := r.Header.Values("Origin")
	return len(origins) == 1 && strings.EqualFold(origins[0], "http://"+r.Host)
}

func (s *server) authorized(handler http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		keys := r.Header.Values("X-Probe-Key")
		if len(keys) != 1 {
			http.Error(w, "probe key required", http.StatusUnauthorized)
			return
		}
		hash := sha256.Sum256([]byte(keys[0]))
		if subtle.ConstantTimeCompare(hash[:], s.keyHash[:]) != 1 {
			http.Error(w, "invalid probe key", http.StatusUnauthorized)
			return
		}
		if (r.URL.Path == "/offer" || len(r.Header.Values("Origin")) != 0) && !sameOrigin(r) {
			http.Error(w, "same origin required", http.StatusForbidden)
			return
		}
		handler(w, r)
	}
}

func serveWS(w http.ResponseWriter, r *http.Request) {
	if !sameOrigin(r) {
		http.Error(w, "same origin required", http.StatusForbidden)
		return
	}
	conn, err := websocket.Accept(w, r, nil)
	if err != nil {
		return
	}
	defer conn.CloseNow()
	conn.SetReadLimit(256)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	kind, _, err := conn.Read(ctx)
	if err == nil && kind == websocket.MessageText {
		_ = conn.Write(ctx, websocket.MessageText, []byte("kk-lan-probe-echo"))
	}
}

func writeJSON(w http.ResponseWriter, value any) error {
	w.Header().Set("Content-Type", "application/json")
	return json.NewEncoder(w).Encode(value)
}

func digest(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func (s *server) lockFiles(ctx context.Context) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case s.files <- struct{}{}:
		return nil
	}
}

// Check the closest existing ancestor before creating anything. The runner
// supplies a private tmpfs at /tmp or at an ancestor of the fixed probe path.
func requireTmpfs() error {
	for dir := originalDir; ; dir = filepath.Dir(dir) {
		var stat unix.Statfs_t
		err := unix.Statfs(dir, &stat)
		if err == nil {
			if stat.Type != unix.TMPFS_MAGIC {
				return errors.New("probe storage is not tmpfs")
			}
			return nil
		}
		if !errors.Is(err, os.ErrNotExist) || dir == "/tmp" {
			return err
		}
	}
}

func (s *server) publish(ctx context.Context, transport string, data []byte) (receipt, error) {
	if len(data) > maxUpload {
		return receipt{}, errInvalidPNG
	}
	config, err := png.DecodeConfig(bytes.NewReader(data))
	if err != nil || config.Width != inputWidth || config.Height != inputHeight {
		return receipt{}, errInvalidPNG
	}
	if _, err := png.Decode(bytes.NewReader(data)); err != nil {
		return receipt{}, errInvalidPNG
	}
	if err := s.lockFiles(ctx); err != nil {
		return receipt{}, err
	}
	defer func() { <-s.files }()
	if err := ctx.Err(); err != nil {
		return receipt{}, err
	}
	if err := requireTmpfs(); err != nil {
		return receipt{}, err
	}
	if err := os.MkdirAll(originalDir, 0700); err != nil {
		return receipt{}, err
	}
	part := originalPath + ".part"
	file, err := os.OpenFile(part, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return receipt{}, err
	}
	defer os.Remove(part)
	_, writeErr := file.Write(data)
	if err := errors.Join(writeErr, file.Close()); err != nil {
		return receipt{}, err
	}
	if err := ctx.Err(); err != nil {
		return receipt{}, err
	}
	if err := os.Rename(part, originalPath); err != nil {
		return receipt{}, err
	}
	return receipt{Transport: transport, Bytes: len(data), SHA256: digest(data)}, nil
}

func (s *server) upload(w http.ResponseWriter, r *http.Request) {
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxUpload))
	if err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			http.Error(w, "upload exceeds 1 MiB", http.StatusRequestEntityTooLarge)
		} else {
			http.Error(w, "invalid upload body", http.StatusBadRequest)
		}
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), fileTimeout)
	defer cancel()
	res, err := s.publish(ctx, "http", data)
	switch {
	case errors.Is(err, errInvalidPNG):
		http.Error(w, errInvalidPNG.Error(), http.StatusBadRequest)
	case err != nil:
		http.Error(w, "publication failed", http.StatusServiceUnavailable)
	default:
		_ = writeJSON(w, res)
	}
}

func (s *server) readPublished(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), fileTimeout)
	defer cancel()
	if err := s.lockFiles(ctx); err != nil {
		http.Error(w, "read timed out", http.StatusServiceUnavailable)
		return
	}
	defer func() { <-s.files }()
	info, err := os.Lstat(originalPath)
	if errors.Is(err, os.ErrNotExist) {
		http.Error(w, "no published PNG", http.StatusNotFound)
		return
	}
	if err != nil || !info.Mode().IsRegular() || info.Size() > maxUpload {
		http.Error(w, "published PNG unavailable", http.StatusInternalServerError)
		return
	}
	tier := runtime.ImageInputTier(r.URL.Query().Get("tier"))
	switch tier {
	case runtime.ImageInputTierP720, runtime.ImageInputTierP1080, runtime.ImageInputTierOriginal:
	default:
		http.Error(w, "unknown image tier", http.StatusBadRequest)
		return
	}
	call := runtime.CapabilityCall{
		InvocationID:   "probe-read",
		CapabilityID:   "fs.read",
		Arguments:      json.RawMessage(`{"path":"` + originalPath + `"}`),
		TimeoutMillis:  fileTimeout.Milliseconds(),
		MaxOutputBytes: 8 << 20,
		ImageInputTier: tier,
	}
	res, err := s.read(ctx, call, runtime.CapabilityContext{})
	if err != nil || res.Error || len(res.Contents) != 1 || res.Contents[0].Type != "binary" {
		http.Error(w, "fs.read failed", http.StatusInternalServerError)
		return
	}
	readBytes := res.Contents[0].Bytes
	scaled, err := png.DecodeConfig(bytes.NewReader(readBytes))
	if err != nil {
		http.Error(w, "fs.read did not return a PNG", http.StatusInternalServerError)
		return
	}
	originalBytes, err := os.ReadFile(originalPath)
	if err != nil {
		http.Error(w, "could not verify published PNG", http.StatusInternalServerError)
		return
	}
	original, err := png.DecodeConfig(bytes.NewReader(originalBytes))
	if err != nil {
		http.Error(w, "published PNG is invalid", http.StatusInternalServerError)
		return
	}
	_, stagingErr := os.Lstat(originalPath + ".part")
	_ = writeJSON(w, readReport{
		StagingAbsent: errors.Is(stagingErr, os.ErrNotExist),
		OriginalWidth: original.Width, OriginalHeight: original.Height,
		ReadWidth: scaled.Width, ReadHeight: scaled.Height,
		SHA256After: digest(originalBytes), ReadBytes: len(readBytes), ReadSHA256: digest(readBytes),
	})
}

func (s *server) configureRTC(ip netip.Addr) *ice.UDPMuxDefault {
	port, portErr := strconv.Atoi(os.Getenv("PROBE_UDP"))
	if portErr != nil || port < 1 || port > 65535 {
		return nil
	}
	udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: ip.AsSlice(), Port: port})
	if err != nil {
		return nil
	}
	logs := &logging.DefaultLoggerFactory{Writer: io.Discard}
	udpMux := ice.NewUDPMuxDefault(ice.UDPMuxParams{UDPConn: udp, Logger: logs.NewLogger("ice")})
	settings := webrtc.SettingEngine{LoggerFactory: logs}
	settings.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	settings.SetICEUDPMux(udpMux)
	settings.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	// Do not query or contact addresses advertised in the offer. The full browser
	// peer initiates checks against the one LAN address advertised in the answer.
	settings.SetLite(true)
	settings.SetSCTPMaxMessageSize(maxChunk)
	s.rtc = webrtc.NewAPI(webrtc.WithSettingEngine(settings))
	s.ip, s.port = ip, port
	return udpMux
}

func (s *server) offer(w http.ResponseWriter, r *http.Request) {
	if s.rtc == nil {
		http.Error(w, "RTC unavailable; use POST /upload for HTTP", http.StatusServiceUnavailable)
		return
	}
	mediaType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || mediaType != "application/json" {
		http.Error(w, "application/json required", http.StatusUnsupportedMediaType)
		return
	}
	var input struct {
		Type string `json:"type"`
		SDP  string `json:"sdp"`
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxOffer))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&input); err != nil || input.Type != "offer" || input.SDP == "" || decoder.Decode(new(json.RawMessage)) != io.EOF {
		http.Error(w, "invalid offer JSON", http.StatusBadRequest)
		return
	}
	offer := webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: input.SDP}
	desc, err := offer.Unmarshal()
	if err != nil || len(desc.MediaDescriptions) != 1 {
		http.Error(w, "single data channel media section required", http.StatusBadRequest)
		return
	}
	section := desc.MediaDescriptions[0]
	media := section.MediaName
	_, lite := desc.Attribute("ice-lite")
	if lite || media.Media != "application" || media.Port.Value == 0 ||
		!slices.Equal(media.Protos, []string{"UDP", "DTLS", "SCTP"}) ||
		!slices.Equal(media.Formats, []string{"webrtc-datachannel"}) {
		http.Error(w, "full ICE data-channel offer required", http.StatusBadRequest)
		return
	}
	// Learn the browser endpoint only from authenticated ICE checks, not from
	// offer-provided destinations (including mDNS host names).
	isCandidate := func(a sdp.Attribute) bool { return a.IsICECandidate() }
	desc.Attributes = slices.DeleteFunc(desc.Attributes, isCandidate)
	section.Attributes = slices.DeleteFunc(section.Attributes, isCandidate)
	remoteSDP, err := desc.Marshal()
	if err != nil {
		http.Error(w, "invalid offer SDP", http.StatusBadRequest)
		return
	}
	offer.SDP = string(remoteSDP)

	select {
	case s.peers <- struct{}{}:
	default:
		http.Error(w, "RTC peer busy", http.StatusConflict)
		return
	}
	pc, err := s.rtc.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		<-s.peers
		http.Error(w, "RTC peer unavailable", http.StatusServiceUnavailable)
		return
	}
	peerCtx, cancel := context.WithTimeout(context.Background(), peerTimeout)
	keepPeer := false
	defer func() {
		if !keepPeer {
			cancel()
		}
		go func() {
			<-peerCtx.Done()
			_ = pc.Close()
			<-s.peers
		}()
	}()
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state == webrtc.PeerConnectionStateFailed || state == webrtc.PeerConnectionStateClosed {
			cancel()
		}
	})
	var accepted bool // Pion dispatches data channel openings serially.
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		if accepted || dc.Label() != "probe" || !dc.Ordered() || dc.MaxRetransmits() != nil || dc.MaxPacketLifeTime() != nil {
			cancel()
			return
		}
		accepted = true
		dc.OnClose(cancel)
		s.receivePNG(peerCtx, dc)
	})
	if err := pc.SetRemoteDescription(offer); err != nil {
		http.Error(w, "RTC offer rejected", http.StatusBadRequest)
		return
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		http.Error(w, "could not create RTC answer", http.StatusBadRequest)
		return
	}
	gathered := webrtc.GatheringCompletePromise(pc)
	if err := pc.SetLocalDescription(answer); err != nil {
		http.Error(w, "could not configure RTC answer", http.StatusServiceUnavailable)
		return
	}
	ctx, stopGather := context.WithTimeout(r.Context(), gatherTimeout)
	defer stopGather()
	select {
	case <-gathered:
	case <-ctx.Done():
		http.Error(w, "RTC gathering timed out", http.StatusGatewayTimeout)
		return
	case <-peerCtx.Done():
		http.Error(w, "RTC peer closed", http.StatusServiceUnavailable)
		return
	}
	local := pc.LocalDescription()
	if !s.hasBridgeCandidates(local) {
		http.Error(w, "bridge RTC candidate unavailable; use POST /upload for HTTP", http.StatusServiceUnavailable)
		return
	}
	keepPeer = writeJSON(w, local) == nil
}

func (s *server) hasBridgeCandidates(local *webrtc.SessionDescription) bool {
	if local == nil {
		return false
	}
	desc, err := local.Unmarshal()
	if err != nil || len(desc.MediaDescriptions) != 1 {
		return false
	}
	count := 0
	for _, attr := range desc.MediaDescriptions[0].Attributes {
		if attr.Key != "candidate" {
			continue
		}
		c, err := ice.UnmarshalCandidate(attr.Value)
		if err != nil || c.Type() != ice.CandidateTypeHost || c.NetworkType() != ice.NetworkTypeUDP4 || c.Address() != s.ip.String() || c.Port() != s.port {
			return false
		}
		count++
	}
	// Pion emits both component 1 and 2 for the same UDP endpoint.
	return count > 0
}

func (s *server) receivePNG(ctx context.Context, dc *webrtc.DataChannel) {
	var data []byte
	finished := false
	// Pion delivers ordered messages serially on this channel's read loop.
	dc.OnMessage(func(msg webrtc.DataChannelMessage) {
		if finished || ctx.Err() != nil {
			return
		}
		if !msg.IsString && len(msg.Data) > 0 && len(msg.Data) <= maxChunk && len(data)+len(msg.Data) <= maxUpload {
			data = append(data, msg.Data...)
			return
		}
		finished = true
		defer func() { data = nil }()
		if !msg.IsString || string(msg.Data) != "commit" {
			_ = dc.SendText(`{"error":"expected bounded binary chunks followed by commit"}`)
			return
		}
		fileCtx, cancel := context.WithTimeout(ctx, fileTimeout)
		defer cancel()
		res, err := s.publish(fileCtx, "rtc", data)
		if err != nil {
			if errors.Is(err, errInvalidPNG) {
				_ = dc.SendText(`{"error":"expected a valid 2560x1440 PNG"}`)
			} else {
				_ = dc.SendText(`{"error":"publication failed"}`)
			}
			return
		}
		body, _ := json.Marshal(res)
		_ = dc.SendText(string(body))
	})
}
