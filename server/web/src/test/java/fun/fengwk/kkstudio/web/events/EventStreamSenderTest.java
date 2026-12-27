package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.mux.Frame;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.web.events.EventStreamSender.Result;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class EventStreamSenderTest {
  @Test
  void boundedEncodingStopsBeforeVisitingTheTailAndSeparatesQueuePressure() {
    var mapper = JsonMapper.builder().build();
    var sender =
        new EventStreamSender(
            mock(MuxStream.class), new ApplicationEventSettings(3, 5, 1000, 1000), null, null);
    var history =
        new AbstractList<String>() {
          public int size() {
            return 1_000_000;
          }

          public String get(int index) {
            if (index > 10) {
              throw new AssertionError("serialized beyond the generator buffer");
            }
            return "中".repeat(4096);
          }
        };
    assertEquals(
        Result.TOO_LARGE, sender.enqueueEvent(out -> mapper.writeValue(out, history), null));
    assertEquals(Result.TOO_LARGE, sender.enqueueEvent(out -> mapper.writeValue(out, "中!"), null));
    assertEquals(Result.ACCEPTED, sender.enqueueEvent(out -> mapper.writeValue(out, "中"), null));
    assertEquals(Result.BACKPRESSURE, sender.enqueueEvent(out -> mapper.writeValue(out, 1), null));
    sender.finish();
    assertEquals(Result.CLOSED, sender.enqueueEvent(out -> mapper.writeValue(out, 1), null));
  }

  @Test
  void browserInboundCeilingBoundsFrameEvenWhenServerBudgetIsLarger() {
    var sender =
        new EventStreamSender(
            mock(MuxStream.class),
            new ApplicationEventSettings(4, 32L * 1024 * 1024, 1000, 1000),
            null,
            null);
    byte[] chunk = new byte[1024 * 1024];
    assertEquals(
        Result.TOO_LARGE,
        sender.enqueueEvent(
            out -> {
              try {
                for (int i = 0; i < 16; i++) {
                  out.write(chunk);
                }
                out.write(new byte[1]);
              } catch (IOException failure) {
                throw new UncheckedIOException(failure);
              }
            },
            null));
    sender.finish();
  }

  @Test
  @Timeout(10)
  void nonReadingPeerLeavesMessageInFlightUntilDeadlineResetsOnlyThatStream() throws Exception {
    // Drive the send deadline explicitly while the peer withholds its per-stream credits.
    ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    var deadline = new ArrayBlockingQueue<Runnable>(1);
    when(scheduler.schedule(any(Runnable.class), eq(10_000L), eq(TimeUnit.MILLISECONDS)))
        .thenAnswer(
            invocation -> {
              deadline.add(invocation.getArgument(0));
              return mock(ScheduledFuture.class);
            });
    InetAddress loopback = InetAddress.getLoopbackAddress();
    try (ServerSocket listener = new ServerSocket(0, 1, loopback);
        Socket clientSocket = new Socket(loopback, listener.getLocalPort());
        Socket serverSocket = listener.accept();
        MuxSession client = MuxSession.plaintext(carrier(clientSocket), true);
        MuxSession server = MuxSession.plaintext(carrier(serverSocket), false)) {
      var incoming = client.open("events", 1, new byte[0]);
      var outgoing = server.accept();
      outgoing.acknowledge(new byte[0]);
      incoming.awaitAcknowledgment();
      var settings = new ApplicationEventSettings(1, 1024 * 1024, 10_000, 30_000);
      var sender = new EventStreamSender(outgoing, settings, scheduler, Thread.currentThread());
      assertEquals(Result.ACCEPTED, sender.enqueue("x".repeat(512 * 1024))); // Twice the window.
      sender.start();
      Runnable expire = deadline.poll(5, TimeUnit.SECONDS);
      assertNotNull(expire);
      assertEquals(Result.BACKPRESSURE, sender.enqueue("second"));
      expire.run();

      var next = server.open("events", 1, new byte[0]);
      client.accept().acknowledge(new byte[0]);
      next.awaitAcknowledgment(); // This OPEN follows the reset on the same carrier.
      var failure = assertThrows(MuxException.class, () -> incoming.input().read());
      assertEquals(MuxException.TIMEOUT, failure.code());
      assertEquals(EventFrameCodec.BACKPRESSURE, failure.getMessage());
    }
  }

  @Test
  @Timeout(10)
  void writesOneLengthPrefixedEventInOneDataFrame() throws Exception {
    // The length prefix and its payload share one write.
    ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    when(scheduler.schedule(any(Runnable.class), eq(10_000L), eq(TimeUnit.MILLISECONDS)))
        .thenReturn(mock(ScheduledFuture.class));
    AtomicInteger dataFrames = new AtomicInteger();
    InetAddress loopback = InetAddress.getLoopbackAddress();
    try (ServerSocket listener = new ServerSocket(0, 1, loopback);
        Socket clientSocket = new Socket(loopback, listener.getLocalPort());
        Socket serverSocket = listener.accept();
        MuxSession client = MuxSession.plaintext(carrier(clientSocket), true);
        MuxSession server =
            MuxSession.plaintext(countingCarrier(serverSocket, dataFrames), false)) {
      var incoming = client.open("events", 1, new byte[0]);
      var outgoing = server.accept();
      outgoing.acknowledge(new byte[0]);
      incoming.awaitAcknowledgment();
      var sender =
          new EventStreamSender(
              outgoing,
              new ApplicationEventSettings(1, 1024, 10_000, 30_000),
              scheduler,
              Thread.currentThread());
      byte[] payload = "event".getBytes(StandardCharsets.UTF_8);
      assertEquals(Result.ACCEPTED, sender.enqueue("event"));
      sender.start();

      DataInputStream input = new DataInputStream(incoming.input());
      assertEquals(payload.length, input.readInt());
      assertArrayEquals(payload, input.readNBytes(payload.length));
      assertEquals(1, dataFrames.get());
      sender.finish();
      assertEquals(-1, input.read());
    }
  }

  @Test
  void queueBudgetCountsUtf8PayloadBytesAndNotPrefixes() {
    // Two UTF-8 messages fit exactly, but a further byte does not even with free message slots.
    var settings = new ApplicationEventSettings(4, 6, 10_000, 30_000);
    var sender = new EventStreamSender(null, settings, null, null);
    assertEquals(Result.ACCEPTED, sender.enqueue("中"));
    assertEquals(Result.ACCEPTED, sender.enqueue("文"));
    assertEquals(Result.BACKPRESSURE, sender.enqueue("!"));
  }

  private static MuxTransport carrier(Socket socket) throws IOException {
    InputStream input = socket.getInputStream();
    OutputStream output = socket.getOutputStream();
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return input;
      }

      @Override
      public OutputStream output() {
        return output;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }

  private static MuxTransport countingCarrier(Socket socket, AtomicInteger dataFrames)
      throws IOException {
    InputStream input = socket.getInputStream();
    OutputStream delegate = socket.getOutputStream();
    OutputStream output =
        new OutputStream() {
          @Override
          public void write(int value) throws IOException {
            delegate.write(value);
          }

          @Override
          public void write(byte[] bytes, int offset, int length) throws IOException {
            if (length >= 4
                && Byte.toUnsignedInt(bytes[offset + 2]) == 1
                && Byte.toUnsignedInt(bytes[offset + 3]) == Frame.Type.DATA.ordinal()) {
              dataFrames.incrementAndGet();
            }
            delegate.write(bytes, offset, length);
          }

          @Override
          public void close() throws IOException {
            delegate.close();
          }
        };
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return input;
      }

      @Override
      public OutputStream output() {
        return output;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }
}
