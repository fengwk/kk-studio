package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.EMPTY;
import static fun.fengwk.kkstudio.mux.Frame.Type.*;
import static fun.fengwk.kkstudio.mux.MuxException.*;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * A single Mux connection. A reader never waits for an application stream consumer. All session and
 * stream state is guarded by the session monitor; only the two I/O loops touch the carrier's byte
 * streams. Application waits are interruptible and do not close the connection.
 */
public final class MuxSession implements AutoCloseable {
  static final int STREAM_WINDOW = 262144;
  static final int CONNECTION_WINDOW = 1048576;
  static final int MAX_STREAMS = 128;
  static final int MAX_CONTROL = 1024;
  private static final long MAX_ID = 0xffff_ffffL;
  private static final long AUTH_LIMIT = Duration.ofSeconds(10).toNanos();
  private static final long DRAIN_LIMIT = Duration.ofSeconds(30).toNanos();
  private static final long PING_IDLE = Duration.ofSeconds(15).toNanos();
  private static final long READ_IDLE = Duration.ofSeconds(45).toNanos();

  private enum Phase {
    HANDSHAKE,
    AUTHENTICATING,
    READY
  }

  private final MuxTransport carrier;
  private final boolean initiator;
  private final boolean encrypted;
  private final LongSupplier clock;
  private final ArrayDeque<Frame> control = new ArrayDeque<>();
  private final LinkedHashSet<MuxStream> pendingData = new LinkedHashSet<>();
  private final ArrayDeque<MuxStream> incoming = new ArrayDeque<>();
  private final Map<Integer, MuxStream> streams = new HashMap<>();
  // Parity-strided ranges record which peer IDs actually opened, including refusals and gaps.
  private final TreeMap<Long, Long> peerHistory = new TreeMap<>();
  private Phase phase;
  private long stageStart;
  private long lastRead;
  private long lastWrite;
  private long drainStart;
  private long nextLocal;
  private long lastPeer;
  private long lastAccepted;
  private int peerStreams;
  private int localStreams;
  private int sendWindow = CONNECTION_WINDOW;
  private int receiveWindow = CONNECTION_WINDOW;
  private NoiseIk.CipherState sender;
  private AuthRequest authRequest;
  private byte[] authAck;
  private boolean sentGoAway;
  private MuxException peerGoAway;
  private boolean authSent;
  private boolean authAckWriting;
  private IOException terminal;
  private IOException closed;
  private Thread timer;

  /** Start over a carrier already authenticated by its owner (e.g. a browser WebSocket). */
  public static MuxSession plaintext(MuxTransport carrier, boolean initiator) {
    return new MuxSession(carrier, initiator, null, null, null, System::nanoTime, true);
  }

  /** Start Noise IK as initiator, pinning the responder's raw 32-byte X25519 public key. */
  public static MuxSession initiateNoise(
      MuxTransport carrier, PrivateKey localStatic, byte[] responderPublic, byte[] authPayload) {
    return new MuxSession(
        carrier,
        true,
        Objects.requireNonNull(localStatic),
        responderPublic,
        authPayload,
        System::nanoTime,
        true);
  }

  /** Start Noise IK as responder. The caller must validate and answer the AUTH request. */
  public static MuxSession respondNoise(MuxTransport carrier, PrivateKey localStatic) {
    return new MuxSession(
        carrier, false, Objects.requireNonNull(localStatic), null, null, System::nanoTime, true);
  }

  /** Serialize a JDK X25519 private key's corresponding Noise public key. */
  public static byte[] noisePublicKey(PrivateKey privateKey) throws GeneralSecurityException {
    return NoiseIk.publicKey(privateKey);
  }

  MuxSession(
      MuxTransport carrier,
      boolean initiator,
      PrivateKey localStatic,
      byte[] remoteStatic,
      byte[] authPayload,
      LongSupplier clock,
      boolean automaticTimer) {
    this.carrier = Objects.requireNonNull(carrier);
    this.initiator = initiator;
    this.encrypted = localStatic != null;
    this.clock = clock;
    phase = encrypted ? Phase.HANDSHAKE : Phase.READY;
    stageStart = lastRead = lastWrite = clock.getAsLong();
    nextLocal = initiator ? 1 : 2;
    Frame auth = null;
    byte[] pinned = null;
    if (encrypted && initiator) {
      if (remoteStatic.length != 32) {
        throw new IllegalArgumentException("Noise static key must be 32 bytes");
      }
      pinned = remoteStatic.clone();
      auth = Frame.control(AUTH, 0, authPayload);
      checkOutbound(auth);
    }
    Frame first = auth;
    byte[] peerKey = pinned;
    if (automaticTimer) {
      timer = Thread.ofVirtual().name("mux-timer").unstarted(this::timerLoop);
      timer.start();
    }
    Thread.ofVirtual().name("mux-reader").start(() -> readLoop(localStatic, peerKey, first));
    Thread.ofVirtual().name("mux-writer").start(this::writeLoop);
  }

  /**
   * Authenticated candidate identity and untrusted AUTH contents; validate both before accepting.
   */
  public record AuthRequest(byte[] peerStatic, byte[] payload) {
    public AuthRequest {
      peerStatic = peerStatic.clone();
      payload = payload.clone();
    }

    @Override
    public byte[] peerStatic() {
      return peerStatic.clone();
    }

    @Override
    public byte[] payload() {
      return payload.clone();
    }
  }

  public synchronized AuthRequest awaitAuthentication() throws IOException {
    if (!encrypted || initiator) {
      throw new IllegalStateException("Only a Noise responder receives AUTH");
    }
    while (authRequest == null) {
      checkRunning();
      if (phase == Phase.READY) {
        throw new IllegalStateException("AUTH already accepted");
      }
      awaitChange();
    }
    checkRunning();
    return authRequest;
  }

  public synchronized void authenticate(byte[] response) throws IOException {
    checkRunning();
    if (authRequest == null || authAck != null || phase != Phase.AUTHENTICATING) {
      throw new IllegalStateException("No pending AUTH request");
    }
    Frame ack = Frame.control(AUTH_ACK, 0, response);
    checkOutbound(ack);
    enqueue(ack);
    authAck = ack.body();
  }

  public synchronized void rejectAuthentication() throws IOException {
    checkRunning();
    if (authRequest == null || authAck != null || phase != Phase.AUTHENTICATING) {
      throw new IllegalStateException("No pending AUTH request");
    }
    fail(new MuxException(UNAUTHORIZED, "Authentication rejected"));
  }

  /** Wait for the profile to permit opening streams, returning a copy of any AUTH_ACK payload. */
  public synchronized byte[] awaitReady() throws IOException {
    while (phase != Phase.READY || authAckWriting) {
      checkRunning();
      awaitChange();
    }
    checkRunning();
    return authAck == null ? EMPTY : authAck.clone();
  }

  public synchronized MuxStream open(String name, int priority, byte[] parameters)
      throws IOException {
    requireReady();
    if (sentGoAway || peerGoAway != null || localStreams == MAX_STREAMS) {
      throw new MuxException(REFUSED_STREAM, "Connection not accepting new streams");
    }
    if (nextLocal > MAX_ID) {
      goAway(NO_ERROR, "Stream IDs exhausted");
      throw new MuxException(REFUSED_STREAM, "Stream IDs exhausted");
    }
    if (name.isEmpty() || name.length() > 255 || name.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
      throw new IllegalArgumentException("Invalid stream name");
    }
    int id = (int) nextLocal;
    byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
    int prefix = 1 + nameBytes.length;
    if (parameters.length > maxFrameBody() - Frame.HEADER_SIZE - prefix) {
      throw new IllegalArgumentException("OPEN parameters too large");
    }
    byte[] payload =
        ByteBuffer.allocate(prefix + parameters.length)
            .put((byte) nameBytes.length)
            .put(nameBytes)
            .put(parameters)
            .array();
    Frame open = new Frame(OPEN, 0, priority, id, payload);
    checkOutbound(open);
    enqueue(open);
    MuxStream stream = new MuxStream(this, id, true, priority, name, parameters.clone());
    streams.put(id, stream);
    localStreams++;
    nextLocal += 2;
    return stream;
  }

  /** Wait for the next peer OPEN. The caller must acknowledge or reset the returned stream. */
  public synchronized MuxStream accept() throws IOException {
    while (incoming.isEmpty()) {
      checkRunning();
      if (sentGoAway || peerGoAway != null) {
        throw new MuxException(REFUSED_STREAM, "Connection draining");
      }
      awaitChange();
    }
    checkRunning();
    return incoming.removeFirst();
  }

  /** Stop opening and accepting new streams, allowing acknowledged streams to drain. */
  public synchronized void goAway(int code, String reason) throws IOException {
    requireReady();
    if (sentGoAway) {
      return;
    }
    Frame frame = goAwayFrame(code, reason);
    checkOutbound(frame);
    enqueue(frame);
    sentGoAway = true;
    drainStart = clock.getAsLong();
    for (MuxStream stream : incomingUnacknowledged()) {
      reset(stream, REFUSED_STREAM, "Connection draining");
    }
  }

  private MuxStream[] incomingUnacknowledged() {
    return streams.values().stream()
        .filter(s -> !s.local && s.acknowledgment == null)
        .toArray(MuxStream[]::new);
  }

  @Override
  public synchronized void close() {
    shutdown(new IOException("Mux session closed"));
  }

  synchronized void acknowledge(MuxStream stream, byte[] parameters) throws IOException {
    checkStream(stream);
    if (stream.local || stream.acknowledgment != null) {
      throw new IllegalStateException("No pending OPEN to acknowledge");
    }
    Frame ack = Frame.control(OPEN_ACK, stream.id, parameters);
    checkOutbound(ack);
    enqueue(ack);
    stream.acknowledgment = ack.body();
    lastAccepted = Math.max(lastAccepted, stream.id());
  }

  synchronized byte[] awaitAcknowledgment(MuxStream stream) throws IOException {
    if (!stream.local) {
      throw new IllegalStateException("Only the opening side receives OPEN_ACK");
    }
    while (stream.acknowledgment == null) {
      checkStream(stream);
      awaitChange();
    }
    return stream.acknowledgment.clone();
  }

  synchronized void reset(MuxStream stream, int code, String reason) throws IOException {
    if (streams.get(stream.id) != stream) {
      return;
    }
    checkRunning();
    Frame frame = resetFrame(stream.id, code, reason);
    checkOutbound(frame);
    enqueue(frame);
    retire(stream, new MuxException(code, reason));
  }

  synchronized void finish(MuxStream stream) throws IOException {
    if (stream.localFin) {
      return;
    }
    checkStream(stream);
    requireAcceptedForReply(stream);
    stream.localFin = true;
    if (stream.pending == null) {
      enqueue(Frame.control(FIN, stream.id, EMPTY));
    }
  }

  synchronized int read(MuxStream stream, byte[] bytes, int offset, int length) throws IOException {
    while (true) {
      if (stream.failure != null) {
        throw stream.failure;
      }
      if (stream.buffered() > 0) {
        if (terminal != null && streams.containsKey(stream.id)) {
          throw terminal;
        }
        int count = stream.drain(bytes, offset, length);
        if (streams.containsKey(stream.id)) {
          credit(stream.id, count);
        }
        return count;
      }
      if (stream.remoteFin) {
        return -1;
      }
      checkRunning();
      awaitChange();
    }
  }

  synchronized int write(MuxStream stream, byte[] bytes, int offset, int length)
      throws IOException {
    while (true) {
      checkStream(stream);
      requireAcceptedForReply(stream);
      if (stream.localFin) {
        throw new MuxException(STREAM_CLOSED, "Local send direction closed");
      }
      int count =
          Math.min(Math.min(stream.sendWindow, sendWindow), Math.min(length, Frame.MAX_DATA));
      if (stream.pending == null && count > 0) {
        stream.pending =
            new Frame(
                DATA,
                0,
                stream.priority,
                stream.id,
                Arrays.copyOfRange(bytes, offset, offset + count));
        pendingData.add(stream);
        notifyAll();
        return count;
      }
      awaitChange();
    }
  }

  private void requireAcceptedForReply(MuxStream stream) {
    if (!stream.local && stream.acknowledgment == null) {
      throw new IllegalStateException("Acknowledge incoming OPEN before replying");
    }
  }

  private void readLoop(PrivateKey localStatic, byte[] peerKey, Frame auth) {
    NoiseIk.CipherState receiver = null;
    try {
      if (encrypted) {
        NoiseIk.Result keys = NoiseIk.handshake(carrier, initiator, localStatic, peerKey);
        receiver = keys.receiver();
        synchronized (this) {
          long now = clock.getAsLong();
          if (expire(now)) {
            keys.sender().clear();
            return;
          }
          sender = keys.sender();
          phase = Phase.AUTHENTICATING;
          stageStart = now;
          if (auth != null) {
            enqueue(auth);
          }
          notifyAll();
        }
        peerKey = keys.remoteStatic();
      }
      while (true) {
        byte[] body = Records.read(carrier.input());
        if (body == null) {
          synchronized (this) {
            shutdown(
                peerGoAway != null ? peerGoAway : new EOFException("Mux carrier closed by peer"));
          }
          return;
        }
        Frame frame = Frame.decode(receiver == null ? body : receiver.decrypt(body));
        synchronized (this) {
          long now = clock.getAsLong();
          if (expire(now) || terminal != null) {
            return;
          }
          lastRead = now;
          receive(frame, peerKey);
        }
      }
    } catch (MuxException e) {
      synchronized (this) {
        fail(e);
      }
    } catch (IOException | GeneralSecurityException e) {
      ioFailure(e);
    } finally {
      if (receiver != null) {
        receiver.clear();
      }
    }
  }

  private void writeLoop() {
    try {
      while (true) {
        Frame frame;
        NoiseIk.CipherState cipher;
        synchronized (this) {
          while ((frame = nextFrame()) == null) {
            if (closed != null) {
              return;
            }
            awaitChange();
          }
          cipher = sender;
        }
        byte[] body = frame.encode();
        Records.write(carrier.output(), cipher == null ? body : cipher.encrypt(body));
        if (frame.type() == AUTH_ACK) {
          synchronized (this) {
            expire(clock.getAsLong());
            authAckWriting = false;
            notifyAll();
          }
        }
      }
    } catch (IOException | GeneralSecurityException e) {
      ioFailure(e);
    } finally {
      synchronized (this) {
        if (sender != null) {
          sender.clear();
          sender = null;
        }
      }
    }
  }

  private Frame nextFrame() throws IOException {
    long now = clock.getAsLong();
    if (expire(now)) {
      return null;
    }
    Frame frame = control.pollFirst();
    if (frame != null) {
      switch (frame.type()) {
        case FIN -> {
          MuxStream stream = streams.get(frame.streamId());
          if (stream != null) {
            stream.finSent = true;
            finishIfDone(stream);
          }
        }
        case AUTH -> authSent = true;
        case AUTH_ACK -> {
          // Accept inbound frames once ACK is in flight, but keep the deadline until it is written.
          phase = Phase.READY;
          authAckWriting = true;
          authRequest = null;
        }
        case WINDOW_UPDATE -> returnReceiveCredit(frame);
        default -> {}
      }
    } else if (terminal != null || (sentGoAway && streams.isEmpty())) {
      shutdown(terminal == null ? new EOFException("Mux drained") : terminal);
      return null;
    } else if (phase == Phase.READY) {
      MuxStream selected = null;
      for (MuxStream stream : pendingData) {
        if (stream.pending.body().length <= sendWindow
            && (selected == null || stream.priority < selected.priority)) {
          selected = stream;
        }
      }
      if (selected != null) {
        pendingData.remove(selected);
        frame = selected.pending;
        selected.pending = null;
        int size = frame.body().length;
        sendWindow -= size;
        selected.sendWindow -= size;
        if (selected.localFin) {
          enqueue(Frame.control(FIN, selected.id, EMPTY));
        }
      }
    }
    if (frame != null) {
      lastWrite = now;
      notifyAll();
    }
    return frame;
  }

  private void returnReceiveCredit(Frame update) {
    int count = update.intAt(0);
    if (update.streamId() == 0) {
      receiveWindow += count;
    } else {
      MuxStream stream = streams.get(update.streamId());
      if (stream != null) {
        stream.receiveWindow += count;
      }
    }
  }

  private void receive(Frame frame, byte[] peerKey) throws IOException {
    if (phase != Phase.READY) {
      if (frame.type() == GOAWAY) {
        shutdown(new MuxException(frame.intAt(4), frame.reason(8)));
      } else if (frame.type() == AUTH && !initiator && authRequest == null) {
        authRequest = new AuthRequest(peerKey, frame.body());
        notifyAll();
      } else if (frame.type() == AUTH_ACK && initiator && authSent) {
        authAck = frame.body();
        phase = Phase.READY;
        notifyAll();
      } else {
        throw Frame.protocol("Frame not allowed before AUTH_ACK");
      }
      return;
    }
    switch (frame.type()) {
      case AUTH, AUTH_ACK -> throw Frame.protocol("Unexpected authentication frame");
      case PING -> {
        if (frame.flags() == 0) {
          enqueue(new Frame(PING, 1, 0, 0, frame.body()));
        }
      }
      case GOAWAY -> receiveGoAway(frame);
      case OPEN -> receiveOpen(frame);
      default -> receiveStreamFrame(frame);
    }
  }

  private void receiveGoAway(Frame frame) {
    peerGoAway = new MuxException(frame.intAt(4), frame.reason(8));
    long cutoff = Integer.toUnsignedLong(frame.intAt(0));
    control.removeIf(
        queued ->
            queued.streamId() != 0
                && localId(queued.streamId())
                && Integer.toUnsignedLong(queued.streamId()) > cutoff);
    for (MuxStream stream : streams.values().toArray(MuxStream[]::new)) {
      if (stream.local && stream.id() > cutoff) {
        retire(stream, new MuxException(REFUSED_STREAM, "Above peer GOAWAY cutoff"));
      }
    }
    notifyAll();
  }

  private void receiveOpen(Frame frame) throws IOException {
    long id = Integer.toUnsignedLong(frame.streamId());
    if (id <= lastPeer || localId(frame.streamId())) {
      throw Frame.protocol("Non-increasing or wrong-parity OPEN ID");
    }
    Map.Entry<Long, Long> previous = peerHistory.lastEntry();
    if (previous != null && lastPeer + 2 == id) {
      peerHistory.put(previous.getKey(), id);
    } else {
      peerHistory.put(id, id);
    }
    lastPeer = id;
    if (sentGoAway || peerGoAway != null || peerStreams == MAX_STREAMS) {
      int code = sentGoAway || peerGoAway != null ? REFUSED_STREAM : TOO_MANY_STREAMS;
      enqueue(resetFrame(frame.streamId(), code, ""));
      return;
    }
    byte[] body = frame.body();
    int length = Byte.toUnsignedInt(body[0]);
    MuxStream stream =
        new MuxStream(
            this,
            frame.streamId(),
            false,
            frame.priority(),
            new String(body, 1, length, StandardCharsets.US_ASCII),
            Arrays.copyOfRange(body, 1 + length, body.length));
    streams.put(stream.id, stream);
    peerStreams++;
    incoming.add(stream);
    notifyAll();
  }

  private void receiveStreamFrame(Frame frame) throws IOException {
    int id = frame.streamId();
    if (id == 0) { // Only connection WINDOW_UPDATE reaches this branch.
      sendWindow = addWindow(sendWindow, frame.intAt(0));
      notifyAll();
      return;
    }
    MuxStream stream = streams.get(id);
    if (stream == null && !wasOpened(id)) {
      throw Frame.protocol("Frame references an unopened stream");
    }
    if (frame.type() == DATA) {
      receiveData(stream, frame);
    } else if (stream != null) {
      switch (frame.type()) {
        case OPEN_ACK -> {
          if (!stream.local || stream.acknowledgment != null) {
            throw Frame.protocol("Unexpected OPEN_ACK");
          }
          stream.acknowledgment = frame.body();
        }
        case FIN -> {
          if (stream.remoteFin || (stream.local && stream.acknowledgment == null)) {
            throw Frame.protocol("Unexpected FIN");
          }
          stream.remoteFin = true;
          finishIfDone(stream);
        }
        case RST -> retire(stream, new MuxException(frame.intAt(0), frame.reason(4)));
        case WINDOW_UPDATE -> stream.sendWindow = addWindow(stream.sendWindow, frame.intAt(0));
        default -> throw new AssertionError(frame.type());
      }
      notifyAll();
    }
  }

  private void receiveData(MuxStream stream, Frame frame) throws IOException {
    int count = frame.body().length;
    if (count > receiveWindow || (stream != null && count > stream.receiveWindow)) {
      throw flowError();
    }
    if (stream != null) {
      if (stream.remoteFin
          || frame.priority() != stream.priority
          || (stream.local && stream.acknowledgment == null)) {
        throw Frame.protocol("Unexpected DATA for stream state");
      }
      stream.receiveWindow -= count;
      stream.append(frame.body());
    }
    receiveWindow -= count;
    credit(0, count);
    notifyAll();
  }

  private boolean localId(int id) {
    return (id & 1) == (initiator ? 1 : 0);
  }

  private boolean wasOpened(int id) {
    long unsigned = Integer.toUnsignedLong(id);
    if (localId(id)) {
      return unsigned < nextLocal;
    }
    Map.Entry<Long, Long> range = peerHistory.floorEntry(unsigned);
    return range != null && unsigned <= range.getValue();
  }

  private void finishIfDone(MuxStream stream) {
    if (stream.finSent && stream.remoteFin) {
      retire(stream, null);
    }
  }

  private void retire(MuxStream stream, IOException failure) {
    streams.remove(stream.id);
    incoming.remove(stream);
    pendingData.remove(stream);
    stream.pending = null;
    if (stream.local) {
      localStreams--;
    } else {
      peerStreams--;
    }
    if (failure != null) {
      stream.failure = failure;
      stream.discard();
    }
    notifyAll();
  }

  private static int addWindow(int available, int increment) throws MuxException {
    if (available > Integer.MAX_VALUE - increment) {
      throw flowError();
    }
    return available + increment;
  }

  private static MuxException flowError() {
    return new MuxException(FLOW_CONTROL_ERROR, "Window exceeded or overflowed");
  }

  private void credit(int id, int amount) throws IOException {
    enqueue(Frame.control(WINDOW_UPDATE, id, ByteBuffer.allocate(4).putInt(amount).array()));
  }

  private void enqueue(Frame frame) throws IOException {
    if (control.size() == MAX_CONTROL) {
      shutdown(new MuxException(FLOW_CONTROL_ERROR, "Control queue overflow"));
      throw closed;
    }
    control.addLast(frame);
    notifyAll();
  }

  private Frame goAwayFrame(int code, String reason) {
    return Frame.control(GOAWAY, 0, reasonBytes(reason, (int) lastAccepted, code));
  }

  private static Frame resetFrame(int id, int code, String reason) {
    return Frame.control(RST, id, reasonBytes(reason, code));
  }

  private static byte[] reasonBytes(String reason, int... words) {
    byte[] utf8 = reason.getBytes(StandardCharsets.UTF_8);
    ByteBuffer payload = ByteBuffer.allocate(words.length * 4 + utf8.length);
    for (int word : words) {
      payload.putInt(word);
    }
    return payload.put(utf8).array();
  }

  private int maxFrameBody() {
    return Records.MAX_BODY - (encrypted ? NoiseIk.TAG : 0);
  }

  private void checkOutbound(Frame frame) {
    try {
      frame.validate();
      if (frame.body().length + Frame.HEADER_SIZE > maxFrameBody()) {
        throw Frame.protocol("Frame exceeds profile record size");
      }
    } catch (MuxException e) {
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }

  private void checkRunning() throws IOException {
    if (closed != null) {
      throw closed;
    }
    if (terminal != null) {
      throw terminal;
    }
  }

  private void checkStream(MuxStream stream) throws IOException {
    if (stream.failure != null) {
      throw stream.failure;
    }
    checkRunning();
    if (!streams.containsKey(stream.id)) {
      throw new MuxException(STREAM_CLOSED, "Stream closed");
    }
  }

  private void requireReady() throws IOException {
    checkRunning();
    if (phase != Phase.READY || authAckWriting) {
      throw new IllegalStateException("Mux authentication not complete");
    }
  }

  private void awaitChange() throws InterruptedIOException {
    try {
      wait();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted waiting for Mux");
    }
  }

  private void timerLoop() {
    try {
      while (true) {
        Thread.sleep(250);
        tick();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  synchronized void tick() {
    long now = clock.getAsLong();
    if (!expire(now)
        && terminal == null
        && phase == Phase.READY
        && now - lastRead >= PING_IDLE
        && now - lastWrite >= PING_IDLE
        && control.isEmpty()) {
      control.add(Frame.control(PING, 0, ByteBuffer.allocate(8).putLong(now).array()));
      notifyAll();
    }
  }

  private boolean expire(long now) {
    if (closed == null) {
      if ((sentGoAway || terminal != null) && now - drainStart >= DRAIN_LIMIT) {
        shutdown(terminal != null ? terminal : new MuxException(TIMEOUT, "GOAWAY drain timed out"));
      } else if (terminal == null
          && (phase != Phase.READY || authAckWriting)
          && now - stageStart >= AUTH_LIMIT) {
        shutdown(new MuxException(TIMEOUT, "Noise handshake or authentication timed out"));
      } else if (terminal == null && phase == Phase.READY && now - lastRead >= READ_IDLE) {
        shutdown(new MuxException(TIMEOUT, "Peer idle timeout"));
      }
    }
    return closed != null;
  }

  private synchronized void ioFailure(Exception cause) {
    shutdown(
        cause instanceof IOException io ? io : new IOException("Noise connection failed", cause));
  }

  private void fail(MuxException failure) {
    if (closed != null || terminal != null) {
      return;
    }
    if (phase == Phase.HANDSHAKE || (encrypted && initiator && !authSent)) {
      // Never send a frame ahead of the initiator's AUTH, or during the handshake.
      shutdown(failure);
    } else {
      terminal = failure;
      drainStart = clock.getAsLong();
      control.clear();
      control.add(goAwayFrame(failure.code(), failure.getMessage()));
      notifyAll();
    }
  }

  private void shutdown(IOException cause) {
    if (closed != null) {
      return;
    }
    closed = terminal == null ? cause : terminal;
    for (MuxStream stream : streams.values()) {
      stream.failure = closed;
      stream.pending = null;
      stream.discard();
    }
    streams.clear();
    incoming.clear();
    pendingData.clear();
    control.clear();
    peerHistory.clear();
    authRequest = null;
    if (timer != null) {
      timer.interrupt();
    }
    notifyAll();
    try {
      carrier.close();
    } catch (IOException e) {
      if (e != closed) {
        closed.addSuppressed(e);
      }
    }
  }
}
