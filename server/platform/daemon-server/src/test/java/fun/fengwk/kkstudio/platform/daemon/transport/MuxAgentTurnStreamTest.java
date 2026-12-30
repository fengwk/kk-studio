package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.Frame;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.Records;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.server.LocalAgentOnlyRoute;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxAgentTurnStreamTest {
  private final HandshakeTimers timers = new HandshakeTimers();

  @AfterEach
  void stopTimers() {
    timers.shutdownNow();
  }

  @Test
  void subscribesThroughReadySessionWithoutIde() throws Exception {
    try (var pair = MuxTestPair.open();
        var route = new LocalAgentOnlyRoute()) {
      var streams = new DaemonMuxIdeStreams(route.identity(), pair.client(), timers);
      streams.bind(route.connect(streams));
      var client = route.client();
      var request = openAt(5);
      var opening = new FutureTask<>(() -> client.subscribe(request));
      Thread.startVirtualThread(opening);
      var peer = pair.peer().accept();
      assertEquals("agent-turn", peer.name());
      assertEquals(request, AgentTurnOpen.parseFrom(peer.parameters()));
      peer.acknowledge(new byte[0]);
      try (var subscription = opening.get(2, TimeUnit.SECONDS)) {
        writeMessage(peer, event(6));
        assertEquals(event(6), subscription.readEvent());
      }
    }
  }

  // OPEN is the only handshake step; the helper future lets this thread drive both Mux endpoints.
  @Test
  void readsConsecutiveEventsAndOnlyExplicitlyAcknowledgesCommittedCursor() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(Long.MAX_VALUE));
      assertEquals("agent-turn", opened.peer().name());
      assertEquals(
          Long.MAX_VALUE, AgentTurnOpen.parseFrom(opened.peer().parameters()).getCommittedCursor());
      writeMessage(opened.peer(), event(Long.MIN_VALUE));
      writeMessage(opened.peer(), event(Long.MIN_VALUE + 1));
      AgentTurnEvent first = opened.client().readEvent();
      AgentTurnEvent second = opened.client().readEvent();
      assertEquals(Long.MIN_VALUE, first.getCursor());
      assertEquals(Long.MIN_VALUE + 1, second.getCursor());
      assertEquals(second.getCursor(), cursor(opened.client(), "receivedCursor"));
      assertEquals(Long.MAX_VALUE, cursor(opened.client(), "acknowledgedCursor"));

      opened.client().acknowledge(second.getCursor());
      opened.client().acknowledge(second.getCursor());
      assertEquals(second.getCursor(), cursor(opened.client(), "acknowledgedCursor"));
      assertIllegalAck(opened.client(), Long.MAX_VALUE);
      opened.client().finish();
      assertIoMessage("AgentTurn stream is closed", opened.client()::readEvent);
      assertIoMessage(
          "AgentTurn stream is closed", () -> opened.client().acknowledge(second.getCursor()));
      AgentTurnAck ack = readAck(opened.peer());
      assertEquals(second.getCursor(), ack.getCommittedCursor());
      assertEquals(ack, readAck(opened.peer()));
      assertEquals(-1, opened.peer().input().read());
    }
  }

  @Test
  void buffersAllEventsFromOneDataFrameBeforeReturningFirstEvent() throws Exception {
    // A raw peer keeps both messages in one DATA frame; the first read must credit its whole
    // buffer.
    InetAddress loopback = InetAddress.getLoopbackAddress();
    try (ServerSocket listener = new ServerSocket(0, 1, loopback);
        Socket clientSocket = new Socket(loopback, listener.getLocalPort());
        Socket peer = listener.accept();
        MuxSession session = MuxSession.plaintext(MuxTestPair.carrier(clientSocket), true)) {
      peer.setSoTimeout(5000);
      FutureTask<AgentTurnSubscription> openTask = openAsync(session, openAt(0));
      Frame open = readFrame(peer);
      assertEquals(Frame.Type.OPEN, open.type());
      Records.write(
          peer.getOutputStream(),
          new Frame(Frame.Type.OPEN_ACK, 0, 0, open.streamId(), new byte[0]).encode());
      AgentTurnSubscription client = openTask.get(2, TimeUnit.SECONDS);

      byte[] messages = framedMessages(event(1), event(2));
      Records.write(
          peer.getOutputStream(),
          new Frame(Frame.Type.DATA, 0, 1, open.streamId(), messages).encode());

      assertEquals(1, client.readEvent().getCursor());
      Frame update;
      do {
        update = readFrame(peer);
        assertEquals(Frame.Type.WINDOW_UPDATE, update.type());
        assertTrue(
            update.streamId() == 0 || update.streamId() == open.streamId(),
            "only connection and AgentTurn stream credit should be returned");
      } while (update.streamId() != open.streamId());
      assertEquals(messages.length, ByteBuffer.wrap(update.payload()).getInt());
      assertEquals(2, client.readEvent().getCursor());
    }
  }

  // Identity, encoded size, and protobuf extensions are rejected before an OPEN is sent.
  @Test
  void rejectsInvalidOpenIdentitySizeUnknownFieldsAndNullArguments() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      MuxSession session = pair.client();
      AgentTurnOpen valid = openAt(0);
      NullPointerException missingSession =
          assertThrows(
              NullPointerException.class, () -> MuxAgentTurnStream.open(null, valid, timers));
      assertEquals("session", missingSession.getMessage());
      NullPointerException missingOpen =
          assertThrows(
              NullPointerException.class, () -> MuxAgentTurnStream.open(session, null, timers));
      assertEquals("open", missingOpen.getMessage());
      assertInvalidOpen(session, valid.toBuilder().setRunId(0L).build());
      assertInvalidOpen(session, valid.toBuilder().setExecutionId(0L).build());
      assertInvalidOpen(session, valid.toBuilder().setStreamEpoch(" ").build());
      assertInvalidOpen(session, valid.toBuilder().setStreamEpoch("x".repeat(1100)).build());
      assertInvalidOpen(
          session,
          valid.toBuilder()
              .setUnknownFields(
                  UnknownFieldSet.newBuilder()
                      .addField(100, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                      .build())
              .build());
    }
  }

  // OPEN returns an IOException for a bad ACK and queues CANCEL before propagating the error.
  @Test
  void rejectsNonemptyOpenAckAndResetsStream() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      FutureTask<AgentTurnSubscription> openTask = openAsync(pair.client(), openAt(0));
      MuxStream peer = pair.peer().accept();
      peer.acknowledge(new byte[] {1});
      ExecutionException openFailure =
          assertThrows(ExecutionException.class, () -> openTask.get(2, TimeUnit.SECONDS));
      assertTrue(openFailure.getCause() instanceof IOException);
      assertEquals("AgentTurn OPEN_ACK must be empty", openFailure.getCause().getMessage());
      assertReset(peer, MuxException.CANCEL);
    }
  }

  @Test
  void interruptCancelsPendingHandshakeAndPreservesTheOriginalFailure() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      var openTask = new FutureTask<>(() -> daemonStreams(pair.client()).openAgentTurn(openAt(0)));
      Thread opener = Thread.startVirtualThread(openTask);
      MuxStream peer = pair.peer().accept();
      // The peer has received OPEN but has not yet sent OPEN_ACK.
      opener.interrupt();
      var failure = assertThrows(ExecutionException.class, () -> openTask.get(2, TimeUnit.SECONDS));
      assertInstanceOf(InterruptedIOException.class, failure.getCause());
      assertReset(peer, MuxException.CANCEL);
    }
  }

  @Test
  void missingOpenAckTimesOutOnlyTheUnconfirmedStream() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      var openTask = openAsync(pair.client(), openAt(0));
      MuxStream peer = pair.peer().accept();
      timers.next().expire().run();

      var failure = assertThrows(ExecutionException.class, () -> openTask.get(2, TimeUnit.SECONDS));
      assertEquals(
          MuxException.TIMEOUT, assertInstanceOf(MuxException.class, failure.getCause()).code());
      assertReset(peer, MuxException.TIMEOUT);

      // A fresh subscription still uses the same Mux carrier.
      Opened next = open(pair, openAt(0));
      next.client().acknowledge(0);
      next.client().finish();
      assertEquals(0, readAck(next.peer()).getCommittedCursor());
      assertEquals(-1, next.peer().input().read());
    }
  }

  @Test
  void confirmedStreamSurvivesPastTheHandshakeDeadline() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(0));
      var deadline = timers.next();
      assertTrue(deadline.future().isCancelled());
      // Even if the scheduler already dispatched the callback, it must not reset the stream.
      deadline.expire().run();
      writeMessage(opened.peer(), event(1));
      assertEquals(1, opened.client().readEvent().getCursor());
    }
  }

  // Unsigned ACK range checks hold, equal ACKs are resent, and FIN follows committed ACK
  // data.
  @Test
  void validatesAckCursorRangeAndMonotonicity() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(0));
      assertIllegalAck(opened.client(), 1);
      writeMessage(opened.peer(), event(1));
      assertEquals(1, opened.client().readEvent().getCursor());
      opened.client().acknowledge(1);
      assertIllegalAck(opened.client(), 0);
      assertIllegalAck(opened.client(), 2);
      opened.client().acknowledge(1);
      opened.client().finish();
      assertEquals(1, readAck(opened.peer()).getCommittedCursor());
      assertEquals(1, readAck(opened.peer()).getCommittedCursor());
      assertEquals(-1, opened.peer().input().read());
    }
  }

  @Test
  void acknowledgesCommittedCursorImmediatelyAfterReopen() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(42));
      opened.client().acknowledge(42);
      opened.client().finish();
      assertEquals(42, readAck(opened.peer()).getCommittedCursor());
      assertEquals(-1, opened.peer().input().read());
    }
  }

  // Event identity, cursor progression, and body validation reject invalid events with exact
  // errors.
  @Test
  void rejectsEventsWithoutBodyOrWithWrongIdentityOrCursor() throws Exception {
    assertRejectedEvent(
        AgentTurnEvent.newBuilder().setRunId(112L).setStreamEpoch("epoch-1").setCursor(1).build(),
        0);
    assertRejectedEvent(
        AgentTurnEvent.newBuilder()
            .setRunId(9133L)
            .setStreamEpoch("epoch-1")
            .setCursor(1)
            .setRuntimeEventJson("{}")
            .build(),
        0);
    assertRejectedEvent(
        event(1).toBuilder()
            .setUnknownFields(
                UnknownFieldSet.newBuilder()
                    .addField(100, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                    .build())
            .build(),
        0);
    assertRejectedEvent(event(0), -1);
    assertRejectedEvent(event(2), 0);
    assertRejectedEvent(event(1).toBuilder().setStreamEpoch("wrong-epoch").build(), 0);
  }

  // Framing and protobuf failures have distinct checked-I/O messages, including truncated
  // payloads.
  @Test
  void rejectsMalformedAndTruncatedEventFrames() throws Exception {
    assertRejectedFrame(ByteBuffer.allocate(4).putInt(0).array(), "Invalid AgentTurnEvent length");
    assertRejectedFrame(
        ByteBuffer.allocate(4).putInt(16 * 1024 * 1024 + 1).array(),
        "Invalid AgentTurnEvent length");
    assertRejectedFrame(new byte[] {0, 0, 0, 1, (byte) 0xff}, "Invalid AgentTurnEvent protobuf");
    assertRejectedFrame(new byte[] {0, 0, 0, 5, 1}, "Truncated AgentTurnEvent");
  }

  // Closing a parked reader must wake it with CANCEL and send the same reset to the peer.
  @Test
  void closeCancelsReadAndResetsPeerStream() throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(0));
      var readTask = new FutureTask<>(opened.client()::readEvent);
      var reader = Thread.startVirtualThread(readTask);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (reader.getState() != Thread.State.WAITING
          && !readTask.isDone()
          && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }
      assertEquals(Thread.State.WAITING, reader.getState(), "reader must be parked before closing");
      opened.client().close();
      var failure = assertThrows(ExecutionException.class, () -> readTask.get(5, TimeUnit.SECONDS));
      assertEquals(
          MuxException.CANCEL, assertInstanceOf(MuxException.class, failure.getCause()).code());
      assertReset(opened.peer(), MuxException.CANCEL);
    }
  }

  private Opened open(MuxTestPair pair, AgentTurnOpen request) throws Exception {
    FutureTask<AgentTurnSubscription> openTask = openAsync(pair.client(), request);
    MuxStream peer = pair.peer().accept();
    peer.acknowledge(new byte[0]);
    return new Opened(openTask.get(2, TimeUnit.SECONDS), peer);
  }

  private FutureTask<AgentTurnSubscription> openAsync(MuxSession session, AgentTurnOpen request) {
    FutureTask<AgentTurnSubscription> openTask =
        new FutureTask<>(() -> daemonStreams(session).openAgentTurn(request));
    Thread.startVirtualThread(openTask);
    return openTask;
  }

  private void assertInvalidOpen(MuxSession session, AgentTurnOpen open) {
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class, () -> MuxAgentTurnStream.open(session, open, timers));
    assertEquals("AgentTurnOpen identity or size is invalid", error.getMessage());
  }

  private static void assertIllegalAck(AgentTurnSubscription subscription, long cursor)
      throws IOException {
    IllegalArgumentException error =
        assertThrows(IllegalArgumentException.class, () -> subscription.acknowledge(cursor));
    assertEquals("ACK cursor must be monotonic and within received events", error.getMessage());
  }

  private static void assertIoMessage(String expected, Executable action) {
    IOException error = assertThrows(IOException.class, action);
    assertEquals(expected, error.getMessage());
  }

  private void assertRejectedEvent(AgentTurnEvent event, long committedCursor) throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(committedCursor));
      writeMessage(opened.peer(), event);
      assertIoMessage(
          "AgentTurnEvent identity, cursor, or body is invalid", opened.client()::readEvent);
    }
  }

  private void assertRejectedFrame(byte[] frame, String expectedMessage) throws Exception {
    try (MuxTestPair pair = MuxTestPair.open()) {
      Opened opened = open(pair, openAt(0));
      opened.peer().output().write(frame);
      opened.peer().output().close();
      assertIoMessage(expectedMessage, opened.client()::readEvent);
    }
  }

  private static void assertReset(MuxStream peer, int expectedCode) throws IOException {
    MuxException reset = assertThrows(MuxException.class, peer.input()::read);
    assertEquals(expectedCode, reset.code());
  }

  private static AgentTurnAck readAck(MuxStream stream) throws IOException {
    DataInputStream input = new DataInputStream(stream.input());
    int length = input.readInt();
    byte[] bytes = input.readNBytes(length);
    if (bytes.length != length) {
      throw new EOFException("truncated ACK");
    }
    return AgentTurnAck.parseFrom(bytes);
  }

  private static void writeMessage(MuxStream stream, AgentTurnEvent event) throws IOException {
    stream.output().write(framedMessages(event));
  }

  private static byte[] framedMessages(AgentTurnEvent... events) throws IOException {
    ByteArrayOutputStream framed = new ByteArrayOutputStream();
    DataOutputStream output = new DataOutputStream(framed);
    for (AgentTurnEvent event : events) {
      byte[] bytes = event.toByteArray();
      output.writeInt(bytes.length);
      output.write(bytes);
    }
    return framed.toByteArray();
  }

  private static AgentTurnEvent event(long cursor) {
    return AgentTurnEvent.newBuilder()
        .setRunId(112L)
        .setStreamEpoch("epoch-1")
        .setCursor(cursor)
        .setRuntimeEventJson("{}")
        .build();
  }

  private static AgentTurnOpen openAt(long cursor) {
    return AgentTurnOpen.newBuilder()
        .setRunId(112L)
        .setExecutionId(9134L)
        .setStreamEpoch("epoch-1")
        .setCommittedCursor(cursor)
        .build();
  }

  private DaemonMuxIdeStreams daemonStreams(MuxSession session) {
    EnvironmentId environmentId = new EnvironmentId(9135L);
    return new DaemonMuxIdeStreams(
        new DaemonConnectionIdentity(environmentId, "daemon-agent-turn"),
        session,
        timers,
        "local-agent"::equals);
  }

  private record Opened(AgentTurnSubscription client, MuxStream peer) {}

  private static final class HandshakeTimers extends ScheduledThreadPoolExecutor {
    private final LinkedBlockingQueue<Deadline> deadlines = new LinkedBlockingQueue<>();

    HandshakeTimers() {
      super(1);
      setRemoveOnCancelPolicy(true);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
      assertEquals(DaemonMuxSession.CONTROL_TIMEOUT_SECONDS, delay);
      assertEquals(TimeUnit.SECONDS, unit);
      // Keep the actual cancellation handle, but let the test advance the deadline explicitly.
      var future = super.schedule(command, Long.MAX_VALUE, TimeUnit.NANOSECONDS);
      deadlines.add(new Deadline(command, future));
      return future;
    }

    Deadline next() throws InterruptedException {
      var deadline = deadlines.poll(2, TimeUnit.SECONDS);
      assertNotNull(deadline, "AgentTurn OPEN must schedule a handshake deadline");
      return deadline;
    }

    private record Deadline(Runnable expire, ScheduledFuture<?> future) {}
  }

  private static Frame readFrame(Socket peer) throws IOException {
    byte[] record = Records.read(peer.getInputStream());
    if (record == null) {
      throw new EOFException("Mux session closed before sending a frame");
    }
    return Frame.decode(record);
  }

  private static long cursor(Object subscription, String name) throws Exception {
    var field = subscription.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.getLong(subscription);
  }
}
