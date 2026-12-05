package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.transport.MuxIdeStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Tests authorization revocation against an actual Java Mux stream rather than a fake exchange. */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class IdeStreamAuthorizationTest {
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final String CHAT_SPACE_ACCESS = "chat_space_access";

  @Test
  void notificationRechecksAuthorizationAndResetsMuxStreamWhileResponseIsPending()
      throws Exception {
    var bus = new TestNotificationBus();
    var authorization = new IdeStreamAuthorization(bus, () -> 0L);
    var authorized = new AtomicBoolean(true);
    var checks = new AtomicInteger();
    var initialCheck = new CountDownLatch(1);
    var deniedCheck = new CountDownLatch(1);
    authorization.start();
    try (var fixture = MuxFixture.open()) {
      MuxIdeStream exchange = MuxIdeStream.open(fixture.studio, request());
      authorization.protect(
          ENV,
          exchange,
          () -> {
            checks.incrementAndGet();
            boolean allowed = authorized.get();
            if (allowed) {
              initialCheck.countDown();
            } else {
              deniedCheck.countDown();
            }
            return allowed;
          });
      MuxStream peerStream = fixture.peer.accept();
      peerStream.acknowledge(new byte[0]);
      assertTrue(initialCheck.await(5, TimeUnit.SECONDS));
      FutureTask<?> pendingResponse = pendingResponse(exchange);

      authorized.set(false);
      bus.notify(CHAT_SPACE_ACCESS);

      assertTrue(deniedCheck.await(5, TimeUnit.SECONDS));
      assertIOException(pendingResponse);
      assertThrows(IOException.class, () -> peerStream.input().read());
      assertEquals(2, checks.get());
    } finally {
      authorization.stop();
    }
  }

  @Test
  void tickClosesAtDeadlineEvenWhenRecheckIsBlockedWithoutDeliveringAResponse() throws Exception {
    var bus = new TestNotificationBus();
    var now = new AtomicLong();
    var authorization = new IdeStreamAuthorization(bus, now::get);
    var blockedCheck = new CountDownLatch(1);
    var releaseCheck = new CountDownLatch(1);
    try (var fixture = MuxFixture.open()) {
      MuxIdeStream exchange = MuxIdeStream.open(fixture.studio, request());
      authorization.protect(
          ENV,
          exchange,
          () -> {
            blockedCheck.countDown();
            try {
              if (!releaseCheck.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release blocked authorization check");
              }
              return true;
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(error);
            }
          });
      MuxStream peerStream = fixture.peer.accept();
      peerStream.acknowledge(new byte[0]);
      assertTrue(blockedCheck.await(5, TimeUnit.SECONDS));
      FutureTask<?> pendingResponse = pendingResponse(exchange);

      now.set(TimeUnit.SECONDS.toNanos(10));
      authorization.tick();

      assertIOException(pendingResponse);
      assertThrows(IOException.class, () -> peerStream.input().read());
    } finally {
      releaseCheck.countDown();
      authorization.stop();
    }
  }

  private static FutureTask<?> pendingResponse(MuxIdeStream exchange) {
    FutureTask<?> pending = new FutureTask<>(exchange::readResponse);
    Thread.startVirtualThread(pending);
    return pending;
  }

  private static void assertIOException(FutureTask<?> pending) throws Exception {
    ExecutionException failure =
        assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
    assertTrue(failure.getCause() instanceof IOException, failure.getCause().toString());
  }

  private static IdeStreamOpen request() {
    return IdeStreamOpen.newBuilder()
        .setViewId("22222222-2222-4222-8222-222222222222")
        .setBindingEpoch(1)
        .setMethod("GET")
        .setPathAndQuery("/pending")
        .setContentLength(0)
        .build();
  }

  private static final class MuxFixture implements AutoCloseable {
    private final MuxSession studio;
    private final MuxSession peer;

    private MuxFixture(MuxSession studio, MuxSession peer) {
      this.studio = studio;
      this.peer = peer;
    }

    private static MuxFixture open() throws IOException {
      try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        Socket studioSocket = new Socket("127.0.0.1", listener.getLocalPort());
        Socket peerSocket = listener.accept();
        return new MuxFixture(
            MuxSession.plaintext(carrier(studioSocket), true),
            MuxSession.plaintext(carrier(peerSocket), false));
      }
    }

    @Override
    public void close() throws IOException {
      studio.close();
      peer.close();
    }

    private static MuxTransport carrier(Socket socket) throws IOException {
      var input = socket.getInputStream();
      var output = socket.getOutputStream();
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

  private static final class TestNotificationBus implements NotificationBus {
    private final Map<String, Consumer<String>> listeners = new HashMap<>();

    @Override
    public void publish(String topic, String payload) {}

    @Override
    public void publishAll(String topic, List<String> payloads) {}

    @Override
    public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {
      listeners.put(topic, onMessage);
    }

    private void notify(String topic) {
      listeners.get(topic).accept("changed");
    }
  }
}
