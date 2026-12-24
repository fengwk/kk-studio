package fun.fengwk.kkstudio.platform.daemon.server;

import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.DAEMON_VERSION;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_ENVIRONMENT_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.OTHER_INSTANCE_ID;
import static fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.readyEnvelope;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.daemon.DaemonRuntimeStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.FakeControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServerTestSupport.Fixture;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 定向回归：单载体虚拟线程下，持有会话 stateLock 等待数据库时，授权签发、撤销与绑定/解绑不得钉死载体线程。
 *
 * <p>子进程固定 virtual-thread scheduler 为单载体，通过真实 {@link DaemonConnectionSession} 的租约写入入口阻塞在 stateLock
 * 内，不使用生产 fault seam。
 */
class DaemonGrantVirtualThreadPinningTest {

  @Test
  void grantDispatchDoesNotPinVirtualThreadsWhileStateLockWaits() throws Exception {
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
      assertTrue(output.contains("COMPLETED"), output);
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
      Fixture fixture = new Fixture();
      FakeControlChannel channel = fixture.openSession("pinning");
      DaemonConnectionSession session = (DaemonConnectionSession) fixture.sessionOf(channel);
      DaemonGrantRegistry registry = fixture.server.grantRegistry();
      session.receive(
          readyEnvelope(ENVIRONMENT_ID, 1L, new DaemonRuntimeStatus(DAEMON_VERSION, null)));

      var owner = new DaemonGrantRegistry.Owner(UUID.randomUUID(), null, UUID.randomUUID());
      String existingReference = UUID.randomUUID().toString();
      Grant existing = grant("ide-data", existingReference, new byte[32]);
      registry.upsert(ENVIRONMENT_ID, INSTANCE_ID, owner, existing);
      Envelope upsert =
          channel.envelopes().stream()
              .filter(envelope -> envelope.getMessageType() == MessageType.GRANT_UPDATE)
              .reduce((first, second) -> second)
              .orElseThrow();
      session.receive(
          Envelope.newBuilder()
              .setEnvironmentId(ENVIRONMENT_ID.value().toString())
              .setMessageType(MessageType.GRANT_ACK)
              .setGrantAck(GrantAck.newBuilder().setSequence(upsert.getGrantUpdate().getSequence()))
              .build());

      CountDownLatch lockHeld = new CountDownLatch(1);
      CountDownLatch releaseDatabase = new CountDownLatch(1);
      CountDownLatch holderDone = new CountDownLatch(1);
      fixture.leaseStore.updateNegotiatedCapabilitiesHook =
          () -> {
            lockHeld.countDown();
            try {
              releaseDatabase.await();
            } catch (InterruptedException error) {
              Thread.currentThread().interrupt();
            }
          };
      Thread holder =
          Thread.ofVirtual()
              .name("db-wait")
              .start(
                  () -> {
                    boolean applied =
                        session.applyCapabilities(channel, Fixture.enabledCapabilities());
                    if (!applied) {
                      fail("capability application failed while holding stateLock");
                    }
                    holderDone.countDown();
                  });
      require(lockHeld.await(5, TimeUnit.SECONDS), "database wait did not acquire stateLock");

      CountDownLatch issueDone = new CountDownLatch(1);
      Thread.ofVirtual()
          .name("grant-issue")
          .start(
              () -> {
                registry.upsert(
                    ENVIRONMENT_ID,
                    INSTANCE_ID,
                    new DaemonGrantRegistry.Owner(UUID.randomUUID(), null, UUID.randomUUID()),
                    grant("ide-data", UUID.randomUUID().toString(), new byte[32]));
                issueDone.countDown();
              });
      awaitQueued(session.stateLock(), 1);

      CountDownLatch revokeStarted = new CountDownLatch(1);
      CountDownLatch revokeDone = new CountDownLatch(1);
      Thread.ofVirtual()
          .name("grant-revoke")
          .start(
              () -> {
                revokeStarted.countDown();
                registry.revoke(
                    ENVIRONMENT_ID,
                    INSTANCE_ID,
                    entry -> entry.grant().getKey().getReference().equals(existingReference));
                revokeDone.countDown();
              });
      require(revokeStarted.await(5, TimeUnit.SECONDS), "revoke virtual thread did not start");

      DaemonGrantRegistry.Sender otherSender = envelope -> DaemonOfferResult.ACCEPTED;
      CountDownLatch bindDone = new CountDownLatch(1);
      Thread.ofVirtual()
          .name("grant-bind")
          .start(
              () -> {
                registry.bind(OTHER_ENVIRONMENT_ID, OTHER_INSTANCE_ID, otherSender);
                registry.unbind(OTHER_ENVIRONMENT_ID, OTHER_INSTANCE_ID, otherSender);
                bindDone.countDown();
              });
      require(bindDone.await(5, TimeUnit.SECONDS), "bind/unbind virtual thread did not complete");

      CountDownLatch unrelated = new CountDownLatch(1);
      Thread.ofVirtual().name("unrelated").start(unrelated::countDown);
      require(unrelated.await(5, TimeUnit.SECONDS), "unrelated virtual thread did not run");

      releaseDatabase.countDown();
      require(holderDone.await(5, TimeUnit.SECONDS), "stateLock holder did not finish");
      require(issueDone.await(5, TimeUnit.SECONDS), "grant issuance did not complete");
      require(revokeDone.await(5, TimeUnit.SECONDS), "grant revocation did not complete");
      holder.join();
      System.out.println("COMPLETED");
      System.out.flush();
    }

    private static void awaitQueued(ReentrantLock lock, int expected) throws InterruptedException {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (lock.getQueueLength() < expected && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }
      require(lock.getQueueLength() >= expected, "grant update did not wait on stateLock");
    }

    private static Grant grant(String streamType, String reference, byte[] subjectKey) {
      return Grant.newBuilder()
          .setKey(
              GrantKey.newBuilder()
                  .setSubjectKey(ByteString.copyFrom(subjectKey))
                  .setStreamType(streamType)
                  .setReference(reference))
          .setBindingEpoch(1)
          .build();
    }

    private static void require(boolean condition, String message) {
      if (!condition) {
        fail(message);
      }
    }

    private static void fail(String message) {
      System.out.println("FAILED " + message);
      System.out.flush();
      System.exit(1);
    }
  }
}
