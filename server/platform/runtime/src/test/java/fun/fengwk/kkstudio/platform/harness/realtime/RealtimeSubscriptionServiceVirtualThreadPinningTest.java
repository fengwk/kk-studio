package fun.fengwk.kkstudio.platform.harness.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 定向回归：数据库调用等待期间，虚拟线程不能因持有监视器而占住单 carrier。
 *
 * <p>子进程固定 virtual-thread scheduler 为单 carrier，通过真实 {@link RealtimeSubscriptionService}
 * 的登记路径制造数据库等待，验证无关虚拟线程仍能运行。
 */
class RealtimeSubscriptionServiceVirtualThreadPinningTest {

  private static final UUID LOCAL = UUID.fromString("00000000-0000-0000-0000-000000000900");
  private static final UUID THREAD = UUID.fromString("00000000-0000-0000-0000-000000000001");

  @Test
  void blockingDatabaseCallDoesNotPinSingleCarrier() throws Exception {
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
                PinningProbe.class.getName())
            .redirectErrorStream(true)
            .start();
    try {
      boolean exited = process.waitFor(30, TimeUnit.SECONDS);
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
      assertTrue(output.contains("UNRELATED_RAN"), output);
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

    private PinningProbe() {}

    public static void main(String[] args) throws Exception {
      JdbcClient jdbc = mock(JdbcClient.class);
      JdbcClient.StatementSpec upsert = mock(JdbcClient.StatementSpec.class);
      CountDownLatch databaseEntered = new CountDownLatch(1);
      CountDownLatch releaseDatabase = new CountDownLatch(1);
      when(jdbc.sql(RealtimeSubscriptionService.UPSERT_SQL)).thenReturn(upsert);
      when(upsert.param(anyString(), any())).thenReturn(upsert);
      when(upsert.update())
          .thenAnswer(
              invocation -> {
                databaseEntered.countDown();
                releaseDatabase.await();
                return 1;
              });
      RealtimeSubscriptionService service =
          new RealtimeSubscriptionService(
              jdbc, LOCAL, properties(), Duration.ofSeconds(1), System::nanoTime);
      Thread registrar = Thread.ofVirtual().start(() -> service.register(THREAD, () -> {}));
      try {
        assertTrue(databaseEntered.await(10, TimeUnit.SECONDS), "database call did not start");
        CountDownLatch progressed = new CountDownLatch(1);
        Thread unrelated = Thread.ofVirtual().start(progressed::countDown);
        try {
          assertTrue(
              progressed.await(5, TimeUnit.SECONDS),
              "single carrier did not advance an unrelated virtual thread");
          unrelated.join(5_000);
          assertTrue(!unrelated.isAlive(), "unrelated virtual task did not finish");
        } finally {
          releaseDatabase.countDown();
          registrar.join(10_000);
        }
        assertTrue(!registrar.isAlive(), "registrar did not finish");
        System.out.println("UNRELATED_RAN");
        System.out.flush();
      } finally {
        releaseDatabase.countDown();
        registrar.join(10_000);
      }
    }

    private static ClusterProperties properties() {
      ClusterProperties properties = new ClusterProperties();
      properties.setInternalUrl("https://node-a.internal:8443");
      properties.setSecret("test-cluster-secret-0123456789abcdef");
      properties.setNodeLease(Duration.ofSeconds(45));
      properties.setHeartbeatInterval(Duration.ofSeconds(15));
      return properties;
    }
  }
}
