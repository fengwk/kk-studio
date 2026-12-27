package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.cluster.ClusterMuxCarrier;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 定向回归：单 carrier 虚拟线程调度下，真实传输与事件发送器上的空闲等待者不能让无关虚拟线程停摆。
 *
 * <p>子进程固定 virtual-thread scheduler 为单 carrier，使用真实的 {@link ClientWebSocketTransport}、{@link
 * EventStreamSender} 与 {@link ClusterMuxCarrier} 建立空闲等待者，验证数据、关闭唤醒以及 JFR 无 {@code
 * jdk.VirtualThreadPinned}。
 */
class WebEventsVirtualThreadPinningTest {

  @Test
  void idleWaitersDoNotPinSingleCarrier(@TempDir Path directory) throws Exception {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classpath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    Process process =
        new ProcessBuilder(
                java,
                "-Djdk.virtualThreadScheduler.parallelism=1",
                "-Djdk.virtualThreadScheduler.maxPoolSize=1",
                "-cp",
                classpath,
                PinningProbe.class.getName(),
                directory.toString())
            .redirectErrorStream(true)
            .start();
    try {
      boolean exited = process.waitFor(60, TimeUnit.SECONDS);
      if (!exited) {
        process.destroyForcibly();
        exited = process.waitFor(30, TimeUnit.SECONDS);
      }
      String output =
          exited
              ? new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
              : "pinning probe did not terminate after destroyForcibly";
      assertTrue(exited, output);
      assertEquals(0, process.exitValue(), output);
      assertTrue(output.contains("NO_PIN"), output);
    } finally {
      process.getInputStream().close();
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor(5, TimeUnit.SECONDS);
      }
    }
  }

  /** test-only 子进程入口。 */
  public static final class PinningProbe {

    private static final int WAITERS = 4;

    private PinningProbe() {}

    public static void main(String[] args) throws Exception {
      Path directory = Path.of(args[0]);
      Path dump = Files.createTempFile(directory, "pinning", ".jfr");
      Recording recording = new Recording();
      recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ZERO).withStackTrace();
      recording.start();
      try {
        runClientWebSocketTransportScenario();
        runEventStreamSenderScenario();
        runClusterMuxCarrierScenario();
      } finally {
        recording.stop();
        recording.dump(dump);
        recording.close();
      }
      long pinned = 0;
      for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
        if (event.getEventType().getName().equals("jdk.VirtualThreadPinned")) {
          pinned++;
        }
      }
      Files.deleteIfExists(dump);
      if (pinned != 0) {
        throw new AssertionError("PINNED=" + pinned);
      }
      System.out.println("NO_PIN");
      System.out.flush();
    }

    private static void runClientWebSocketTransportScenario() throws Exception {
      List<ClientWebSocketTransport> transports = new ArrayList<>();
      List<Thread> waiters = new ArrayList<>();
      CountDownLatch firstStarted = new CountDownLatch(WAITERS);
      CountDownLatch secondStarted = new CountDownLatch(WAITERS);
      CountDownLatch finished = new CountDownLatch(WAITERS);
      int[] firstValues = new int[WAITERS];
      int[] eofValues = new int[WAITERS];
      for (int i = 0; i < WAITERS; i++) {
        ClientWebSocketTransport transport = new ClientWebSocketTransport(fakeSession(), 5_000);
        transports.add(transport);
        int index = i;
        InputStream input = transport.input();
        waiters.add(
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        firstStarted.countDown();
                        firstValues[index] = input.read();
                        secondStarted.countDown();
                        eofValues[index] = input.read();
                        finished.countDown();
                      } catch (IOException error) {
                        throw new UncheckedIOException(error);
                      }
                    }));
      }
      assertTrue(firstStarted.await(10, TimeUnit.SECONDS), "transport waiters did not start");
      Thread.sleep(200);
      awaitUnrelatedVirtualThread();
      for (int i = 0; i < WAITERS; i++) {
        transports.get(i).receive(ByteBuffer.wrap(new byte[] {(byte) (i + 1)}));
      }
      assertTrue(secondStarted.await(10, TimeUnit.SECONDS), "transport waiters were not woken");
      for (int i = 0; i < WAITERS; i++) {
        assertEquals(i + 1, firstValues[i]);
      }
      Thread.sleep(200);
      for (ClientWebSocketTransport transport : transports) {
        transport.close(StatusCode.NORMAL, "test");
      }
      assertTrue(finished.await(10, TimeUnit.SECONDS), "transport waiters did not finish");
      for (int i = 0; i < WAITERS; i++) {
        assertEquals(-1, eofValues[i]);
      }
      joinAll(waiters, "transport waiter");
    }

    private static void runEventStreamSenderScenario() throws Exception {
      InetAddress loopback = InetAddress.getLoopbackAddress();
      ScheduledExecutorService scheduler =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("event-sender-timer").factory());
      try (ServerSocket listener = new ServerSocket(0, 1, loopback);
          Socket clientSocket = new Socket(loopback, listener.getLocalPort());
          Socket serverSocket = listener.accept();
          MuxSession client = MuxSession.plaintext(carrier(clientSocket), true);
          MuxSession server = MuxSession.plaintext(carrier(serverSocket), false)) {
        List<MuxStream> incoming = new ArrayList<>();
        List<EventStreamSender> senders = new ArrayList<>();
        for (int i = 0; i < WAITERS; i++) {
          MuxStream local = client.open("events", 1, new byte[0]);
          MuxStream remote = server.accept();
          remote.acknowledge(new byte[0]);
          local.awaitAcknowledgment();
          incoming.add(local);
          senders.add(
              new EventStreamSender(
                  remote,
                  new ApplicationEventSettings(8, 4096, 5_000, 30_000),
                  scheduler,
                  deadReaderThread()));
        }
        for (EventStreamSender sender : senders) {
          sender.start();
        }
        Thread.sleep(200);
        awaitUnrelatedVirtualThread();
        for (int i = 0; i < WAITERS; i++) {
          assertTrue(
              senders.get(i).enqueue("event-" + i) == EventStreamSender.Result.ACCEPTED,
              "event was not queued");
        }
        for (int i = 0; i < WAITERS; i++) {
          DataInputStream input = new DataInputStream(incoming.get(i).input());
          int length = input.readInt();
          byte[] payload = input.readNBytes(length);
          assertEquals("event-" + i, new String(payload, StandardCharsets.UTF_8));
        }
        for (EventStreamSender sender : senders) {
          sender.finish();
        }
        for (int i = 0; i < WAITERS; i++) {
          assertEquals(-1, incoming.get(i).input().read());
        }
      } finally {
        scheduler.shutdownNow();
      }
    }

    private static void runClusterMuxCarrierScenario() throws Exception {
      List<ClusterMuxCarrier> carriers = new ArrayList<>();
      List<Thread> waiters = new ArrayList<>();
      CountDownLatch firstStarted = new CountDownLatch(WAITERS);
      CountDownLatch secondStarted = new CountDownLatch(WAITERS);
      CountDownLatch finished = new CountDownLatch(WAITERS);
      int[] firstValues = new int[WAITERS];
      int[] eofValues = new int[WAITERS];
      AtomicInteger disconnects = new AtomicInteger();
      for (int i = 0; i < WAITERS; i++) {
        ClusterMuxCarrier carrier =
            new ClusterMuxCarrier(
                ignored -> CompletableFuture.completedFuture(null), disconnects::incrementAndGet);
        carriers.add(carrier);
        int index = i;
        InputStream input = carrier.input();
        waiters.add(
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        firstStarted.countDown();
                        firstValues[index] = input.read();
                        secondStarted.countDown();
                        eofValues[index] = input.read();
                        finished.countDown();
                      } catch (IOException error) {
                        throw new UncheckedIOException(error);
                      }
                    }));
      }
      assertTrue(firstStarted.await(10, TimeUnit.SECONDS), "cluster waiters did not start");
      Thread.sleep(200);
      awaitUnrelatedVirtualThread();
      for (int i = 0; i < WAITERS; i++) {
        assertTrue(
            carriers.get(i).receive(ByteBuffer.wrap(new byte[] {(byte) (i + 1)})),
            "cluster carrier did not accept data");
      }
      assertTrue(secondStarted.await(10, TimeUnit.SECONDS), "cluster waiters were not woken");
      for (int i = 0; i < WAITERS; i++) {
        assertEquals(i + 1, firstValues[i]);
      }
      Thread.sleep(200);
      for (ClusterMuxCarrier carrier : carriers) {
        carrier.close();
      }
      assertTrue(finished.await(10, TimeUnit.SECONDS), "cluster waiters did not finish");
      for (int i = 0; i < WAITERS; i++) {
        assertEquals(-1, eofValues[i]);
      }
      joinAll(waiters, "cluster waiter");
      assertEquals(WAITERS, disconnects.get());
    }

    private static void awaitUnrelatedVirtualThread() throws Exception {
      CountDownLatch progressed = new CountDownLatch(1);
      Thread task = Thread.ofVirtual().start(progressed::countDown);
      try {
        assertTrue(
            progressed.await(5, TimeUnit.SECONDS),
            "single carrier did not advance an unrelated virtual thread");
      } finally {
        task.join(5_000);
      }
      if (task.isAlive()) {
        throw new AssertionError("unrelated virtual task did not finish");
      }
    }

    private static void joinAll(List<Thread> threads, String name) throws Exception {
      for (Thread thread : threads) {
        thread.join(10_000);
        if (thread.isAlive()) {
          throw new AssertionError(name + " did not finish");
        }
      }
    }

    private static Thread deadReaderThread() throws InterruptedException {
      Thread reader = Thread.ofVirtual().start(() -> {});
      reader.join(5_000);
      return reader;
    }

    private static Session fakeSession() {
      return (Session)
          Proxy.newProxyInstance(
              Session.class.getClassLoader(),
              new Class<?>[] {Session.class},
              (proxy, method, args) -> {
                Class<?> returnType = method.getReturnType();
                if (returnType == boolean.class) {
                  return false;
                }
                if (returnType == int.class) {
                  return 0;
                }
                if (returnType == long.class) {
                  return 0L;
                }
                return null;
              });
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
  }
}
