package fun.fengwk.kkstudio.platform.daemon.transport;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Error;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.protocol.Invoke;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnAnswer;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DaemonMuxControlChannelTest {
  private static final int MUX_STREAM_WINDOW_BYTES = 256 * 1024;

  @Test
  void acceptedFramesFlushInOrderAndDrainIsIdempotent() throws Exception {
    // closeAfterFlush flushes in order; a later drain is idempotent and leaves new offers closed.
    try (MuxTestPair pair = MuxTestPair.open();
        var timers = new SignalingTimers(2)) {
      ControlStreams streams = ControlStreams.open(pair);
      DaemonMuxControlChannel channel =
          new DaemonMuxControlChannel(pair.client(), streams.local(), timers);
      try {
        Envelope first = smallEnvelope("first");
        Envelope second = smallEnvelope("second");
        assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(first));
        assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(second));

        channel.closeAfterFlush();
        channel.drain();

        assertEquals(DaemonOfferResult.CLOSED, channel.offer(smallEnvelope("late")));
        assertEquals(first, readControlFrame(streams.peer().input()));
        assertEquals(second, readControlFrame(streams.peer().input()));
        assertEquals(-1, streams.peer().input().read());
      } finally {
        channel.close();
      }
    }
  }

  @Test
  void closeRejectsOffersAndClosesTheSession() throws Exception {
    // An explicit close discards the channel and makes its terminal state visible to offers.
    try (MuxTestPair pair = MuxTestPair.open();
        var timers = new SignalingTimers(0)) {
      ControlStreams streams = ControlStreams.open(pair);
      DaemonMuxControlChannel channel =
          new DaemonMuxControlChannel(pair.client(), streams.local(), timers);
      channel.close();
      assertEquals(DaemonOfferResult.CLOSED, channel.offer(smallEnvelope("closed")));
      assertThrows(IOException.class, pair.client()::awaitReady);
    }
  }

  @Test
  void closeAfterFlushClosesChannelWhenTheMuxSessionIsLost() throws Exception {
    // A failed GOAWAY must fall back to closing the mux and leave offers terminally closed.
    try (MuxTestPair pair = MuxTestPair.open();
        var timers = new SignalingTimers(0)) {
      ControlStreams streams = ControlStreams.open(pair);
      DaemonMuxControlChannel channel =
          new DaemonMuxControlChannel(pair.client(), streams.local(), timers);
      pair.client().close();
      channel.closeAfterFlush();
      assertEquals(DaemonOfferResult.CLOSED, channel.offer(smallEnvelope("session-lost")));
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {ControlFraming.PREFIX_BYTES, 0})
  void acceptsLegalFramesAtTheOutboundMessageLimit(int bytesBelowLimit) throws Exception {
    try (MuxTestPair pair = MuxTestPair.open();
        var timers = new SignalingTimers(0)) {
      ControlStreams streams = ControlStreams.open(pair, "capabilities");
      DaemonMuxControlChannel channel =
          new DaemonMuxControlChannel(
              pair.client(), streams.local(), timers, false, pair.client()::close);
      try {
        int messageSize = ControlFraming.MAX_MESSAGE_BYTES - bytesBelowLimit;
        Envelope frame = invokeOfSize(messageSize);
        assertEquals(messageSize, frame.getSerializedSize());
        assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(frame));
        channel.closeAfterFlush();
        assertTrue(
            frame.equals(readControlFrame(streams.peer().input())), "frame must arrive intact");
        assertEquals(-1, streams.peer().input().read());
      } finally {
        channel.close();
      }
    }
  }

  @Test
  void offerReturnsBusyAtTheExactPendingByteBoundary() throws Exception {
    // Four near-limit frames exceed Mux's 256 KiB stream window; the fourth write stays blocked.
    try (MuxTestPair pair = MuxTestPair.open();
        var timers = new SignalingTimers(4)) {
      ControlStreams streams = ControlStreams.open(pair, "capabilities");
      DaemonMuxControlChannel channel =
          new DaemonMuxControlChannel(
              pair.client(),
              streams.local(),
              timers,
              false,
              () -> {
                DaemonMuxCapabilities.reset(streams.local());
              });
      try {
        Envelope frame = largeAnswerEnvelope(65_534);
        int frameSize = ControlProtocolCodec.encodeFrame(frame).length;
        assertTrue(3L * frameSize < MUX_STREAM_WINDOW_BYTES);
        assertTrue(4L * frameSize > MUX_STREAM_WINDOW_BYTES);
        for (int index = 0; index < 4; index++) {
          assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(frame));
        }
        assertTrue(timers.writeScheduled.await(5, TimeUnit.SECONDS));

        int budget = ControlFraming.MAX_OUTBOUND_BYTES + ControlFraming.PREFIX_BYTES;
        int additionalFramesBeforeBusy = (budget - frameSize) / frameSize;
        assertTrue((long) (additionalFramesBeforeBusy + 1) * frameSize <= budget);
        assertTrue((long) (additionalFramesBeforeBusy + 2) * frameSize > budget);
        assertTrue(additionalFramesBeforeBusy < 256, "byte limit precedes the frame-count limit");
        for (int index = 0; index < additionalFramesBeforeBusy; index++) {
          assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(frame));
        }
        assertEquals(DaemonOfferResult.BUSY, channel.offer(frame));
      } finally {
        channel.close();
      }
    }
  }

  @Test
  void streamResetDuringFlowControlledWriteClosesOnlyBusinessChannel() throws Exception {
    // A peer RST makes the blocked write fail without closing the management carrier.
    try (MuxTestPair pair = MuxTestPair.open();
        var timers = new SignalingTimers(4)) {
      ControlStreams streams = ControlStreams.open(pair, "capabilities");
      var terminated = new CountDownLatch(1);
      DaemonMuxControlChannel channel =
          new DaemonMuxControlChannel(
              pair.client(), streams.local(), timers, false, terminated::countDown);
      try {
        Envelope frame = largeAnswerEnvelope(65_534);
        for (int index = 0; index < 4; index++) {
          assertEquals(DaemonOfferResult.ACCEPTED, channel.offer(frame));
        }
        assertTrue(timers.writeScheduled.await(5, TimeUnit.SECONDS));
        streams.peer().reset(MuxException.CANCEL, "cancel capabilities stream");
        assertTrue(terminated.await(5, TimeUnit.SECONDS));
        assertEquals(DaemonOfferResult.CLOSED, channel.offer(frame));
        var control = ControlStreams.open(pair);
        assertEquals("control", control.peer().name());
      } finally {
        channel.close();
      }
    }
  }

  private static Envelope smallEnvelope(String message) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ERROR)
        .setEnvironmentId(9101L)
        .setError(Error.newBuilder().setMessage(message))
        .build();
  }

  private static Envelope invokeOfSize(int messageSize) {
    Envelope.Builder envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.INVOKE)
            .setEnvironmentId(9101L)
            .setInvocationId("10000000-0000-4000-8000-000000000001")
            .setInvoke(
                Invoke.newBuilder()
                    .setCapabilityId("file.write")
                    .setTimeoutMillis(1000)
                    .setMaxOutputBytes(1024)
                    .setImageInputTier(ImageInputTier.P720));
    // Both this sample and the target use four-byte varints for the nested lengths.
    String prefix = "{\"path\":\"example.txt\",\"content\":\"";
    String suffix = "\"}";
    int sampleLength = 1 << 21;
    envelope.getInvokeBuilder().setArgumentsJson(prefix + "a".repeat(sampleLength) + suffix);
    int overhead = envelope.build().getSerializedSize() - sampleLength;
    envelope
        .getInvokeBuilder()
        .setArgumentsJson(prefix + "a".repeat(messageSize - overhead) + suffix);
    return envelope.build();
  }

  private static Envelope largeAnswerEnvelope(int answerLength) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.LOCAL_TURN_CONTROL)
        .setEnvironmentId(9101L)
        .setLocalTurnControl(
            LocalTurnControl.newBuilder()
                .setRunId(9130L)
                .setRequestId("request")
                .setAnswer(
                    LocalTurnAnswer.newBuilder()
                        .setExecutionId(9112L)
                        .setQuestionId("question")
                        .setAnswerJson("\"" + "a".repeat(answerLength) + "\"")))
        .build();
  }

  private record ControlStreams(MuxStream local, MuxStream peer) {
    static ControlStreams open(MuxTestPair pair) throws IOException {
      return open(pair, "control");
    }

    static ControlStreams open(MuxTestPair pair, String name) throws IOException {
      MuxStream local = pair.client().open(name, 0, new byte[0]);
      MuxStream peer = pair.peer().accept();
      peer.acknowledge(new byte[0]);
      local.awaitAcknowledgment();
      return new ControlStreams(local, peer);
    }
  }

  /** Signals scheduled writes and discards cancelled ten-second safety timers on close. */
  private static final class SignalingTimers extends ScheduledThreadPoolExecutor {
    private final CountDownLatch writeScheduled;

    SignalingTimers(int writes) {
      super(1);
      setRemoveOnCancelPolicy(true);
      setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
      writeScheduled = new CountDownLatch(writes);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
      ScheduledFuture<?> future = super.schedule(command, delay, unit);
      writeScheduled.countDown();
      return future;
    }
  }
}
