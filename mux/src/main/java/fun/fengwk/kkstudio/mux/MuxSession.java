package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.BATCH_CREDIT;
import static fun.fengwk.kkstudio.mux.Frame.EMPTY;
import static fun.fengwk.kkstudio.mux.Frame.MAX_DATA;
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
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * A single Mux connection. A reader never waits for an application stream consumer. All session and
 * stream state is guarded by a session lock; only the two I/O loops touch the carrier's byte
 * streams. Application waits are interruptible and do not close the connection.
 */
public final class MuxSession implements AutoCloseable {
  static final int STREAM_WINDOW = 262144;
  static final int CONNECTION_WINDOW = 1048576;
  static final int MAX_STREAMS = 128;
  static final int MAX_CONTROL = 1024;
  private static final int BATCH_WINDOW = 256 * 1024;
  private static final int BATCH_TIER = 2;
  private static final int[] TIER_QUANTA = {8 * MAX_DATA, 4 * MAX_DATA, MAX_DATA};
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
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();

  // An outbound OPEN carries a stream with no wire ID until the writer selects it.
  private record Outbound(Frame frame, MuxStream opening) {}

  private final ArrayDeque<Outbound> control = new ArrayDeque<>();
  private final Map<Long, Frame> pendingCredits = new HashMap<>();
  private final LinkedHashSet<MuxStream> pendingData = new LinkedHashSet<>();
  private final ArrayDeque<MuxStream> incoming = new ArrayDeque<>();
  private final Map<Integer, MuxStream> streams = new HashMap<>();
  private Phase phase;
  private long stageStart;
  private long lastRead;
  private long lastWrite;
  private long drainStart;
  private long nextLocal;
  private long nextPeer;
  private long lastAccepted;
  private int peerStreams;
  private int localStreams;
  private int sendWindow = CONNECTION_WINDOW;
  private int receiveWindow = CONNECTION_WINDOW;
  private int sendBatchWindow = BATCH_WINDOW;
  private int receiveBatchWindow = BATCH_WINDOW;
  private int tier;
  private int tierBudget = TIER_QUANTA[0];
  private NoiseIk.CipherState sender;
  private AuthRequest authRequest;
  private byte[] authAck;
  private boolean sentGoAway;
  private MuxException peerGoAway;
  private long peerCutoff;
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
    nextPeer = initiator ? 2 : 1;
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

  public AuthRequest awaitAuthentication() throws IOException {
    try (LockGuard ignored = enter()) {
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
  }

  public void authenticate(byte[] response) throws IOException {
    try (LockGuard ignored = enter()) {
      checkRunning();
      if (authRequest == null || authAck != null || phase != Phase.AUTHENTICATING) {
        throw new IllegalStateException("No pending AUTH request");
      }
      Frame ack = Frame.control(AUTH_ACK, 0, response);
      checkOutbound(ack);
      enqueue(ack);
      authAck = ack.body();
    }
  }

  public void rejectAuthentication() throws IOException {
    rejectAuthentication(UNAUTHORIZED);
  }

  /** Reject protected authentication with the supplied wire error code. */
  public void rejectAuthentication(int code) throws IOException {
    try (LockGuard ignored = enter()) {
      checkRunning();
      if (authRequest == null || authAck != null || phase != Phase.AUTHENTICATING) {
        throw new IllegalStateException("No pending AUTH request");
      }
      fail(new MuxException(code, "Authentication rejected"));
    }
  }

  /** Wait for the profile to permit opening streams, returning a copy of any AUTH_ACK payload. */
  public byte[] awaitReady() throws IOException {
    try (LockGuard ignored = enter()) {
      while (phase != Phase.READY || authAckWriting) {
        checkRunning();
        awaitChange();
      }
      checkRunning();
      return authAck == null ? EMPTY : authAck.clone();
    }
  }

  /** Queue an OPEN; the stream can queue optimistic DATA before its wire ID is assigned. */
  public MuxStream open(String name, int priority, byte[] parameters) throws IOException {
    try (LockGuard ignored = enter()) {
      requireReady();
      if (sentGoAway || peerGoAway != null || localStreams == MAX_STREAMS) {
        throw new MuxException(REFUSED_STREAM, "Connection not accepting new streams");
      }
      if (nextLocal > MAX_ID) {
        goAway(NO_ERROR, "Stream IDs exhausted");
        throw new MuxException(REFUSED_STREAM, "Stream IDs exhausted");
      }
      if (name.isEmpty()
          || name.length() > Frame.MAX_NAME
          || !name.chars().allMatch(Frame::isNameCharacter)) {
        throw new IllegalArgumentException("Invalid stream name");
      }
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
      Frame open = new Frame(OPEN, 0, priority, 1, payload);
      checkOutbound(open);
      MuxStream stream = new MuxStream(this, 0, true, priority, name, parameters.clone());
      enqueue(new Outbound(open, stream));
      localStreams++;
      return stream;
    }
  }

  /** Wait for the next peer OPEN. The caller must acknowledge or reset the returned stream. */
  public MuxStream accept() throws IOException {
    try (LockGuard ignored = enter()) {
      while (incoming.isEmpty()) {
        checkRunning();
        if (sentGoAway) {
          throw new MuxException(REFUSED_STREAM, "Connection draining");
        }
        awaitChange();
      }
      checkRunning();
      return incoming.removeFirst();
    }
  }

  /** Stop opening and accepting new streams, allowing acknowledged streams to drain. */
  public void goAway(int code, String reason) throws IOException {
    try (LockGuard ignored = enter()) {
      requireReady();
      if (sentGoAway) {
        return;
      }
      Frame frame = goAwayFrame(code, reason);
      checkOutbound(frame);
      discardUnsentOpens(new MuxException(REFUSED_STREAM, "Connection draining"));
      enqueue(frame);
      sentGoAway = true;
      drainStart = clock.getAsLong();
      for (MuxStream stream : incomingUnacknowledged()) {
        reset(stream, REFUSED_STREAM, "Connection draining");
      }
    }
  }

  private MuxStream[] incomingUnacknowledged() {
    return streams.values().stream()
        .filter(s -> !s.local && !s.ackDispatched)
        .toArray(MuxStream[]::new);
  }

  @Override
  public void close() {
    try (LockGuard ignored = enter()) {
      shutdown(new IOException("Mux session closed"));
    }
  }

  void acknowledge(MuxStream stream, byte[] parameters) throws IOException {
    try (LockGuard ignored = enter()) {
      checkStream(stream);
      if (stream.local || stream.acknowledgment != null) {
        throw new IllegalStateException("No pending OPEN to acknowledge");
      }
      Frame ack = Frame.control(OPEN_ACK, stream.id, parameters);
      checkOutbound(ack);
      enqueue(ack);
      stream.acknowledgment = ack.body();
    }
  }

  byte[] awaitAcknowledgment(MuxStream stream) throws IOException {
    try (LockGuard ignored = enter()) {
      if (!stream.local) {
        throw new IllegalStateException("Only the opening side receives OPEN_ACK");
      }
      while (stream.acknowledgment == null) {
        checkStream(stream);
        awaitChange();
      }
      return stream.acknowledgment.clone();
    }
  }

  void reset(MuxStream stream, int code, String reason) throws IOException {
    try (LockGuard ignored = enter()) {
      if (stream.failure != null || (stream.id != 0 && streams.get(stream.id) != stream)) {
        return;
      }
      // Terminal drain can still retain active streams while GOAWAY is being written. No RESET
      // can be sent then, and throwing the shared terminal exception from close() self-suppresses.
      if (terminal != null) {
        return;
      }
      checkRunning();
      Frame frame = resetFrame(stream.id == 0 ? 1 : stream.id, code, reason);
      checkOutbound(frame);
      if (stream.id == 0) {
        control.removeIf(queued -> queued.opening() == stream);
      } else {
        removeQueuedStreamControls(stream.id);
        enqueue(frame);
      }
      retire(stream, new MuxException(code, reason));
    }
  }

  void finish(MuxStream stream) throws IOException {
    try (LockGuard ignored = enter()) {
      if (stream.localFin) {
        return;
      }
      checkStream(stream);
      requireAcceptedForReply(stream);
      stream.localFin = true;
      if (stream.id != 0 && stream.pending == null) {
        enqueue(Frame.control(FIN, stream.id, EMPTY));
      }
    }
  }

  int read(MuxStream stream, byte[] bytes, int offset, int length) throws IOException {
    try (LockGuard ignored = enter()) {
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
            credit(stream.id, 0, count);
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
  }

  int write(MuxStream stream, byte[] bytes, int offset, int length) throws IOException {
    try (LockGuard ignored = enter()) {
      while (true) {
        checkStream(stream);
        requireAcceptedForReply(stream);
        if (stream.localFin) {
          throw new MuxException(STREAM_CLOSED, "Local send direction closed");
        }
        if (stream.pending == null) {
          // Keep one bounded chunk per stream; only the writer spends window credit.
          int count = Math.min(length, MAX_DATA);
          stream.pending = ByteBuffer.wrap(Arrays.copyOfRange(bytes, offset, offset + count));
          pendingData.add(stream);
          changed.signalAll();
          return count;
        }
        awaitChange();
      }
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
        try (LockGuard ignored = enter()) {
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
          changed.signalAll();
        }
        peerKey = keys.remoteStatic();
      }
      while (true) {
        byte[] body = Records.read(carrier.input());
        if (body == null) {
          try (LockGuard ignored = enter()) {
            shutdown(
                peerGoAway != null ? peerGoAway : new EOFException("Mux carrier closed by peer"));
          }
          return;
        }
        Frame frame = Frame.decode(receiver == null ? body : receiver.decrypt(body));
        try (LockGuard ignored = enter()) {
          long now = clock.getAsLong();
          if (expire(now) || terminal != null) {
            return;
          }
          lastRead = now;
          receive(frame, peerKey);
        }
      }
    } catch (MuxException e) {
      try (LockGuard ignored = enter()) {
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
        try (LockGuard ignored = enter()) {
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
        try (LockGuard ignored = enter()) {
          lastWrite = clock.getAsLong();
          if (frame.type() == OPEN_ACK) {
            lastAccepted = Math.max(lastAccepted, Integer.toUnsignedLong(frame.streamId()));
          } else if (frame.type() == AUTH_ACK) {
            expire(lastWrite);
            authAckWriting = false;
            changed.signalAll();
          }
        }
      }
    } catch (IOException | GeneralSecurityException e) {
      ioFailure(e);
    } finally {
      try (LockGuard ignored = enter()) {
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
    Outbound queued = control.peekFirst();
    if (queued != null && queued.opening() != null && nextLocal > MAX_ID) {
      goAway(NO_ERROR, "Stream IDs exhausted");
    }
    queued = control.pollFirst();
    Frame frame = queued == null ? null : queued.frame();
    if (frame != null) {
      switch (frame.type()) {
        case OPEN -> {
          MuxStream stream = queued.opening();
          stream.id = (int) nextLocal;
          nextLocal += 2;
          streams.put(stream.id, stream);
          frame = new Frame(OPEN, 0, stream.priority, stream.id, frame.body());
          if (stream.localFin && stream.pending == null) {
            enqueue(Frame.control(FIN, stream.id, EMPTY));
          }
        }
        case OPEN_ACK -> streams.get(frame.streamId()).ackDispatched = true;
        case GOAWAY -> {
          // An in-flight ACK completes before this writer can serialize the cutoff.
          byte[] payload = frame.payload();
          ByteBuffer.wrap(payload).putInt((int) lastAccepted);
          frame = Frame.control(GOAWAY, 0, payload);
        }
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
    } else if (phase == Phase.READY && pingDue(now)) {
      frame = Frame.control(PING, 0, ByteBuffer.allocate(8).putLong(now).array());
    } else if (phase == Phase.READY && sendWindow > 0) {
      frame = nextData();
    }
    if (frame != null) {
      changed.signalAll();
    }
    return frame;
  }

  private Frame nextData() throws IOException {
    MuxStream selected = null;
    for (int visited = 0; visited < TIER_QUANTA.length; visited++) {
      if (tier != BATCH_TIER || sendBatchWindow > 0) {
        for (MuxStream stream : pendingData) {
          if (stream.priority == tier && stream.sendWindow > 0) {
            selected = stream;
            break;
          }
        }
      }
      if (selected != null) {
        break;
      }
      advanceTier(); // An inactive or blocked tier does not bank its unused bytes.
    }
    if (selected == null) {
      return null;
    }
    pendingData.remove(selected);
    ByteBuffer pending = selected.pending;
    int size =
        Math.min(
            tierBudget, Math.min(pending.remaining(), Math.min(sendWindow, selected.sendWindow)));
    if (tier == BATCH_TIER) {
      size = Math.min(size, sendBatchWindow);
      sendBatchWindow -= size;
    }
    tierBudget -= size;
    if (tierBudget == 0) {
      advanceTier();
    }
    int offset = pending.position();
    byte[] payload =
        size == pending.capacity()
            ? pending.array()
            : Arrays.copyOfRange(pending.array(), offset, offset + size);
    pending.position(offset + size);
    sendWindow -= size;
    selected.sendWindow -= size;
    if (pending.hasRemaining()) {
      pendingData.add(selected); // Rotate behind other ready streams at this priority.
    } else {
      selected.pending = null;
      if (selected.localFin) {
        enqueue(Frame.control(FIN, selected.id, EMPTY));
      }
    }
    return new Frame(DATA, 0, selected.priority, selected.id, payload);
  }

  private void advanceTier() {
    tier = (tier + 1) % TIER_QUANTA.length;
    tierBudget = TIER_QUANTA[tier];
  }

  private void returnReceiveCredit(Frame update) {
    pendingCredits.remove(creditKey(update.streamId(), update.flags()));
    int count = update.intAt(0);
    if (update.streamId() == 0) {
      receiveWindow += count;
      if (update.flags() == BATCH_CREDIT) {
        receiveBatchWindow += count;
      }
    } else {
      MuxStream stream = streams.get(update.streamId());
      if (stream != null) {
        stream.receiveWindow += count;
      }
    }
  }

  private void receive(Frame frame, byte[] peerKey) throws IOException {
    if (frame.type() == GOAWAY) {
      receiveGoAway(frame);
      return;
    }
    if (phase != Phase.READY) {
      if (frame.type() == AUTH && !initiator && authRequest == null) {
        authRequest = new AuthRequest(peerKey, frame.body());
        changed.signalAll();
      } else if (frame.type() == AUTH_ACK && initiator && authSent) {
        authAck = frame.body();
        phase = Phase.READY;
        changed.signalAll();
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
      case OPEN -> receiveOpen(frame);
      default -> receiveStreamFrame(frame);
    }
  }

  private void receiveGoAway(Frame frame) throws MuxException {
    int id = frame.intAt(0);
    long cutoff = Integer.toUnsignedLong(id);
    if ((id != 0 && (!localId(id) || cutoff >= nextLocal))
        || (peerGoAway != null && cutoff > peerCutoff)) {
      throw Frame.protocol("Invalid GOAWAY cutoff");
    }
    MuxException error = new MuxException(frame.intAt(4), frame.reason(8));
    if (phase != Phase.READY) {
      shutdown(error);
      return;
    }
    peerGoAway = error;
    peerCutoff = cutoff;
    discardUnsentOpens(new MuxException(REFUSED_STREAM, "Connection draining"));
    removeQueuedControls(
        streamId -> localId(streamId) && Integer.toUnsignedLong(streamId) > cutoff);
    for (MuxStream stream : streams.values().toArray(MuxStream[]::new)) {
      if (stream.local && stream.id() > cutoff) {
        retire(stream, new MuxException(REFUSED_STREAM, "Above peer GOAWAY cutoff"));
      }
    }
    changed.signalAll();
  }

  private void receiveOpen(Frame frame) throws IOException {
    long id = Integer.toUnsignedLong(frame.streamId());
    if (id != nextPeer) {
      throw Frame.protocol("Unexpected OPEN ID");
    }
    nextPeer += 2;
    if (sentGoAway || peerStreams == MAX_STREAMS) {
      int code = sentGoAway ? REFUSED_STREAM : TOO_MANY_STREAMS;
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
    changed.signalAll();
  }

  private void receiveStreamFrame(Frame frame) throws IOException {
    int id = frame.streamId();
    if (id == 0) { // Only connection WINDOW_UPDATE reaches this branch.
      int count = frame.intAt(0);
      if (frame.flags() == BATCH_CREDIT) {
        if (count > BATCH_WINDOW - sendBatchWindow) {
          throw flowError();
        }
        sendBatchWindow += count;
      }
      sendWindow = addWindow(sendWindow, count);
      changed.signalAll();
      return;
    }
    MuxStream stream = streams.get(id);
    if (Integer.toUnsignedLong(id) >= (localId(id) ? nextLocal : nextPeer)) {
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
        case RST -> {
          removeQueuedStreamControls(stream.id);
          retire(stream, new MuxException(frame.intAt(0), frame.reason(4)));
        }
        case WINDOW_UPDATE -> stream.sendWindow = addWindow(stream.sendWindow, frame.intAt(0));
        default -> throw new AssertionError(frame.type());
      }
      changed.signalAll();
    }
  }

  private void receiveData(MuxStream stream, Frame frame) throws IOException {
    if (stream != null
        && (stream.remoteFin
            || frame.priority() != stream.priority
            || (stream.local && stream.acknowledgment == null))) {
      throw Frame.protocol("Unexpected DATA for stream state");
    }
    int count = frame.body().length;
    // For retired streams the DATA header still carries the priority, including optimistic
    // DATA for OPENs refused before a stream was created.
    boolean batch = frame.priority() == BATCH_TIER;
    if (count > receiveWindow
        || (batch && count > receiveBatchWindow)
        || (stream != null && count > stream.receiveWindow)) {
      throw flowError();
    }
    if (stream != null) {
      stream.receiveWindow -= count;
      stream.append(frame.body());
    }
    receiveWindow -= count;
    if (batch) {
      receiveBatchWindow -= count;
    }
    credit(0, batch ? BATCH_CREDIT : 0, count);
    changed.signalAll();
  }

  private boolean localId(int id) {
    return (id & 1) == (initiator ? 1 : 0);
  }

  private void removeQueuedStreamControls(int id) {
    // A retired stream cannot send a queued ACK or FIN, or need further stream credit.
    removeQueuedControls(streamId -> streamId == id);
  }

  private void removeQueuedControls(IntPredicate matchesStream) {
    control.removeIf(
        queued -> {
          Frame frame = queued.frame();
          int id = frame.streamId();
          if (queued.opening() != null || id == 0 || !matchesStream.test(id)) {
            return false;
          }
          if (frame.type() == WINDOW_UPDATE) {
            pendingCredits.remove(creditKey(id, frame.flags()));
          }
          return true;
        });
  }

  private void discardUnsentOpens(IOException failure) {
    control.removeIf(
        queued -> {
          if (queued.opening() == null) {
            return false;
          }
          retire(queued.opening(), failure);
          return true;
        });
  }

  private void finishIfDone(MuxStream stream) {
    if (stream.finSent && stream.remoteFin) {
      removeQueuedStreamControls(stream.id);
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
    changed.signalAll();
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

  private static long creditKey(int id, int flags) {
    // Ordinary and batch connection credit must never be coalesced together.
    return ((long) id << 1) | flags;
  }

  private void credit(int id, int flags, int amount) throws IOException {
    long key = creditKey(id, flags);
    Frame update = pendingCredits.get(key);
    if (update == null) {
      update =
          new Frame(WINDOW_UPDATE, flags, 0, id, ByteBuffer.allocate(4).putInt(amount).array());
      enqueue(update);
      pendingCredits.put(key, update);
    } else {
      // Queued frames are owned by the session lock until the writer dequeues them.
      ByteBuffer.wrap(update.body()).putInt(update.intAt(0) + amount);
    }
  }

  private void enqueue(Frame frame) throws IOException {
    enqueue(new Outbound(frame, null));
  }

  private void enqueue(Outbound queued) throws IOException {
    if (control.size() == MAX_CONTROL) {
      shutdown(new MuxException(FLOW_CONTROL_ERROR, "Control queue overflow"));
      throw closed;
    }
    control.addLast(queued);
    changed.signalAll();
  }

  private static Frame goAwayFrame(int code, String reason) {
    return Frame.control(GOAWAY, 0, reasonBytes(reason, 0, code));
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
    if (stream.id != 0 && !streams.containsKey(stream.id)) {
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
      changed.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted waiting for Mux");
    }
  }

  private LockGuard enter() {
    lock.lock();
    return new LockGuard();
  }

  private final class LockGuard implements AutoCloseable {
    @Override
    public void close() {
      lock.unlock();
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

  void tick() {
    try (LockGuard ignored = enter()) {
      long now = clock.getAsLong();
      if (!expire(now) && terminal == null && phase == Phase.READY && pingDue(now)) {
        changed.signalAll();
      }
    }
  }

  private boolean pingDue(long now) {
    return now - lastRead >= PING_IDLE && now - lastWrite >= PING_IDLE;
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

  private void ioFailure(Exception cause) {
    try (LockGuard ignored = enter()) {
      shutdown(
          cause instanceof IOException io ? io : new IOException("Noise connection failed", cause));
    }
  }

  private void fail(MuxException failure) {
    if (expire(clock.getAsLong()) || terminal != null) {
      return;
    }
    if (phase == Phase.HANDSHAKE || (encrypted && initiator && !authSent)) {
      // Never send a frame ahead of the initiator's AUTH, or during the handshake.
      shutdown(failure);
    } else {
      terminal = failure;
      drainStart = clock.getAsLong();
      discardUnsentOpens(failure);
      control.clear();
      pendingCredits.clear();
      control.add(new Outbound(goAwayFrame(failure.code(), failure.getMessage()), null));
      changed.signalAll();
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
    discardUnsentOpens(closed);
    control.clear();
    pendingCredits.clear();
    authRequest = null;
    if (timer != null) {
      timer.interrupt();
    }
    changed.signalAll();
    try {
      carrier.close();
    } catch (IOException e) {
      if (e != closed) {
        closed.addSuppressed(e);
      }
    }
  }
}
