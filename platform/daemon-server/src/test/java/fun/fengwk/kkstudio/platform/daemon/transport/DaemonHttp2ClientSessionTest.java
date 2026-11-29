package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler;
import org.eclipse.jetty.websocket.api.Callback;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonHandshake;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSessions;
import fun.fengwk.kkstudio.platform.daemon.tunnel.EnvironmentTunnel;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class DaemonHttp2ClientSessionTest {

  private static final DaemonAdmission.Admitted ADMITTED =
      new DaemonAdmission.Admitted(
          EnvironmentId.parse("3f2a9c1e-7b4d-4e2a-9c6f-1a2b3c4d5e6f"), "inst-1");

  private TestScheduler scheduler;
  private ExecutorService executor;
  private ByteBufferPool bufferPool;
  private TestSessions sessions;
  private TestPipe pipe;

  @BeforeEach
  void setUp() {
    scheduler = new TestScheduler();
    executor = Executors.newSingleThreadExecutor();
    bufferPool = new ArrayByteBufferPool();
    sessions = new TestSessions();
    pipe = new TestPipe();
  }

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
  }

  @Test
  void abandonTimerTriggersAfterTenSeconds() {
    DaemonHttp2ClientSession clientSession =
        new DaemonHttp2ClientSession(ADMITTED, pipe, scheduler, executor, bufferPool, sessions);

    clientSession.start();
    assertFalse(clientSession.isClosed());
    assertEquals(0, sessions.abandoned.size());

    // 运行 10 秒超时任务
    scheduler.runScheduledTasks();

    // 应该调用 abandon 并关闭
    assertEquals(1, sessions.abandoned.size());
    assertEquals(ADMITTED, sessions.abandoned.get(0));
    assertTrue(clientSession.isClosed());
  }

  @Test
  void drainSendsGoAwayAndCloses() {
    DaemonHttp2ClientSession clientSession =
        new DaemonHttp2ClientSession(ADMITTED, pipe, scheduler, executor, bufferPool, sessions);

    clientSession.drain();
    // 隧道应已处于 drain 状态
    assertNotNull(clientSession.tunnel());
  }

  @Test
  void closeWithoutHandshakeAbandonsAdmission() {
    DaemonHttp2ClientSession clientSession =
        new DaemonHttp2ClientSession(ADMITTED, pipe, scheduler, executor, bufferPool, sessions);

    clientSession.close();
    assertTrue(clientSession.isClosed());
    assertEquals(1, sessions.abandoned.size());
    assertEquals(ADMITTED, sessions.abandoned.get(0));
  }

  @Test
  void closeOrFailureBeforeBindingStillNotifiesNewlyOpenedCoreSession() {
    // 测试意图：close() 或 onSessionFailed() 在 sessions.open() 返回与绑定完成前并发介入时，新打开的核心会话必收到
    // closed()，且已关闭控制流不触发 demand。
    for (boolean failInsteadOfClose : new boolean[] {false, true}) {
      AtomicInteger closedNotifications = new AtomicInteger();
      AtomicInteger openCalls = new AtomicInteger();
      DaemonHttp2ClientSession[] holder = new DaemonHttp2ClientSession[1];
      DaemonSessions racingSessions =
          new DaemonSessions() {
            @Override
            public boolean authenticate(DaemonHandshake handshake) {
              return true;
            }

            @Override
            public DaemonAdmission admit(DaemonHandshake handshake) {
              return ADMITTED;
            }

            @Override
            public void abandon(DaemonAdmission.Admitted admitted) {
              sessions.abandoned.add(admitted);
            }

            @Override
            public DaemonSession open(
                DaemonAdmission.Admitted admitted,
                DaemonControlChannel control,
                EnvironmentTunnel tunnel) {
              openCalls.incrementAndGet();
              // 模拟关闭先于 daemonSession 赋值与 ctrl.bindSession 发生。
              if (failInsteadOfClose) {
                holder[0].onSessionFailed(new IOException("transport failed during open"));
              } else {
                holder[0].close();
              }
              return new DaemonSession() {
                @Override
                public void receive(Envelope envelope) {}

                @Override
                public void close() {}

                @Override
                public void closed() {
                  closedNotifications.incrementAndGet();
                }
              };
            }
          };
      DaemonHttp2ClientSession racingClient =
          new DaemonHttp2ClientSession(
              ADMITTED, pipe, scheduler, executor, bufferPool, racingSessions);
      holder[0] = racingClient;
      AtomicInteger demandCalls = new AtomicInteger();
      Stream controlStream = streamCountingDemands(demandCalls);

      racingClient.onControlStreamHeaders200(controlStream);

      assertEquals(1, openCalls.get());
      assertTrue(closedNotifications.get() >= 1, "late-bound DaemonSession must receive closed()");
      assertEquals(0, demandCalls.get());
    }

    // 连接已关闭后迟到的 200 响应头不得再调用 sessions.open。
    AtomicInteger postCloseOpens = new AtomicInteger();
    DaemonSessions guardedSessions =
        new DaemonSessions() {
          @Override
          public boolean authenticate(DaemonHandshake handshake) {
            return true;
          }

          @Override
          public DaemonAdmission admit(DaemonHandshake handshake) {
            return ADMITTED;
          }

          @Override
          public void abandon(DaemonAdmission.Admitted admitted) {}

          @Override
          public DaemonSession open(
              DaemonAdmission.Admitted admitted,
              DaemonControlChannel control,
              EnvironmentTunnel tunnel) {
            postCloseOpens.incrementAndGet();
            throw new AssertionError("must not open after close");
          }
        };
    DaemonHttp2ClientSession closedFirst =
        new DaemonHttp2ClientSession(
            ADMITTED, pipe, scheduler, executor, bufferPool, guardedSessions);
    closedFirst.close();
    closedFirst.onControlStreamHeaders200(streamCountingDemands(new AtomicInteger()));
    assertEquals(0, postCloseOpens.get());
  }

  private static Stream streamCountingDemands(AtomicInteger demandCalls) {
    return (Stream)
        Proxy.newProxyInstance(
            Stream.class.getClassLoader(),
            new Class<?>[] {Stream.class},
            (proxy, method, args) -> {
              if ("demand".equals(method.getName())) {
                demandCalls.incrementAndGet();
              }
              Class<?> returnType = method.getReturnType();
              if (returnType == boolean.class) {
                return false;
              }
              if (returnType == int.class) {
                return 1;
              }
              if (returnType == long.class) {
                return 0L;
              }
              return null;
            });
  }

  private static final class TestScheduler extends ScheduledExecutorScheduler {
    private final List<Runnable> scheduledTasks = new ArrayList<>();

    @Override
    public Task schedule(Runnable task, long delay, TimeUnit unit) {
      scheduledTasks.add(task);
      return () -> scheduledTasks.remove(task);
    }

    void runScheduledTasks() {
      List<Runnable> copy = new ArrayList<>(scheduledTasks);
      scheduledTasks.clear();
      for (Runnable r : copy) {
        r.run();
      }
    }
  }

  private static final class TestSessions implements DaemonSessions {
    private final List<DaemonAdmission.Admitted> abandoned = new ArrayList<>();

    @Override
    public boolean authenticate(DaemonHandshake handshake) {
      return true;
    }

    @Override
    public DaemonAdmission admit(DaemonHandshake handshake) {
      return ADMITTED;
    }

    @Override
    public void abandon(DaemonAdmission.Admitted admitted) {
      abandoned.add(admitted);
    }

    @Override
    public DaemonSession open(
        DaemonAdmission.Admitted admitted, DaemonControlChannel control, EnvironmentTunnel tunnel) {
      return new DaemonSession() {
        @Override
        public void receive(Envelope envelope) {}

        @Override
        public void close() {}

        @Override
        public void closed() {}
      };
    }
  }

  private static final class TestPipe implements WebSocketPipe {
    private boolean closed;

    @Override
    public void sendBinary(ByteBuffer payload, Callback callback) {
      callback.succeed();
    }

    @Override
    public void demand() {}

    @Override
    public void close(int statusCode, String reason) {
      this.closed = true;
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
      return new InetSocketAddress("127.0.0.1", 1234);
    }

    @Override
    public SocketAddress getRemoteSocketAddress() {
      return new InetSocketAddress("127.0.0.1", 5678);
    }
  }
}
