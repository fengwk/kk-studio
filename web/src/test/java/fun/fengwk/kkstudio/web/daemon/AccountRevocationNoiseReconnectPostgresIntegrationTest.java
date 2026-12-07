package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.RegistrationTokens;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Exercises account revocation through PostgreSQL admission and the production Noise WebSocket. */
class AccountRevocationNoiseReconnectPostgresIntegrationTest extends WebPostgresTestSupport {
  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private StudioNoiseKeys noise;
  @Autowired private EnvironmentService environments;

  @Test
  @EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void disablingOwnerClosesReadyPeerAndTemporarilyRejectsReconnectUntilEnabled(@TempDir Path dir)
      throws Exception {
    var owner = accounts.create("daemon-revocation-owner", "test-password-7", StudioRole.USER);
    var request = new EnvironmentCreateDTO();
    request.setName("Revocation reconnect");
    request.setDaemonConfig(new DaemonConfigDTO());
    var created = environments.create(owner.id(), request);
    String environment = created.getId();
    UUID environmentId = UUID.fromString(environment);

    List<Peer> peers = new ArrayList<>();
    try {
      Peer unbound =
          startPeer(dir, environment, RegistrationTokens.generate(), "unbound", "reject");
      peers.add(unbound);
      awaitPeerExit(unbound, 0);
      assertEquals("rejected", Files.readString(unbound.readyFile()));

      var code =
          environments.issueBindCode(
              owner.id(), EnvironmentId.of(environmentId), created.getVersion());
      String registrationToken =
          environments.redeemBindCode(environment, code.getCode()).orElseThrow().getDaemonToken();
      Peer active = startPeer(dir, environment, registrationToken, "active", "hold");
      peers.add(active);
      awaitPeerReady(active);
      awaitReadyState(environmentId, true);

      assertTemporarilyRejected(dir, environment, registrationToken, "occupied", peers);
      assertTrue(active.process().isAlive(), "registration contention must not close the owner");

      accounts.update(owner.id(), null, null, null, false);
      awaitPeerExit(active, 0);
      awaitReadyState(environmentId, false);

      assertTemporarilyRejected(dir, environment, registrationToken, "disabled", peers);
      awaitReadyState(environmentId, false);

      accounts.update(owner.id(), null, null, null, true);
      Peer recovered = startPeer(dir, environment, registrationToken, "recovered", "hold");
      peers.add(recovered);
      awaitPeerReady(recovered);
      awaitReadyState(environmentId, true);
      Files.writeString(recovered.releaseFile(), "release");
      awaitPeerExit(recovered, 0);
      awaitReadyState(environmentId, false);
    } finally {
      for (Peer peer : peers) {
        peer.stop();
      }
    }
  }

  private void assertTemporarilyRejected(
      Path dir, String environmentId, String token, String name, List<Peer> peers)
      throws Exception {
    Peer attempt = startPeer(dir, environmentId, token, name, "hold");
    peers.add(attempt);
    String output = awaitPeerExit(attempt, 1);
    assertTrue(output.contains("mux error 11"), "Expected GOAWAY UNAVAILABLE: " + output);
    assertFalse(output.contains("mux error 7"));
  }

  private Peer startPeer(Path dir, String environmentId, String token, String name, String mode)
      throws Exception {
    Path peerDir = Files.createDirectory(dir.resolve(name));
    Path ready = peerDir.resolve("ready");
    Path release = peerDir.resolve("release");
    ProcessBuilder builder =
        new ProcessBuilder(
                System.getenv("IDE_MUX_TEST_PEER"), "-test.run=^TestDaemonRegistrationInteropPeer$")
            .redirectErrorStream(true);
    builder.environment().put("DAEMON_REGISTRATION_TEST_MODE", mode);
    builder.environment().put("DAEMON_REGISTRATION_STUDIO_URL", "http://127.0.0.1:" + port);
    builder.environment().put("DAEMON_REGISTRATION_ENVIRONMENT_ID", environmentId);
    builder.environment().put("DAEMON_REGISTRATION_INSTANCE_ID", UUID.randomUUID().toString());
    builder.environment().put("DAEMON_REGISTRATION_TOKEN", token);
    builder
        .environment()
        .put(
            "DAEMON_REGISTRATION_STUDIO_KEY",
            Base64.getEncoder().encodeToString(MuxSession.noisePublicKey(noise.privateKey())));
    builder.environment().put("DAEMON_REGISTRATION_READY_FILE", ready.toString());
    builder.environment().put("DAEMON_REGISTRATION_RELEASE_FILE", release.toString());
    return new Peer(builder.start(), ready, release);
  }

  private void awaitPeerReady(Peer peer) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!Files.exists(peer.readyFile())) {
      if (!peer.process().isAlive()) {
        throw new AssertionError("Noise peer exited before READY: " + peer.output());
      }
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("Noise peer did not reach READY");
      }
      Thread.sleep(20);
    }
    assertEquals("accepted", Files.readString(peer.readyFile()));
  }

  private String awaitPeerExit(Peer peer, int expectedExit) throws Exception {
    assertTrue(peer.process().waitFor(15, TimeUnit.SECONDS), "Noise peer did not exit");
    String output = peer.output();
    assertEquals(expectedExit, peer.process().exitValue(), output);
    return output;
  }

  private void awaitReadyState(UUID environmentId, boolean expected) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Boolean ready =
          jdbc.queryForObject(
              "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY')",
              Boolean.class,
              environmentId);
      if (Boolean.valueOf(expected).equals(ready)) {
        return;
      }
      Thread.sleep(20);
    }
    assertEquals(
        expected,
        jdbc.queryForObject(
            "select exists(select 1 from environment_connection where environment_id = ? and status = 'READY')",
            Boolean.class,
            environmentId));
  }

  private record Peer(Process process, Path readyFile, Path releaseFile) {
    String output() throws IOException {
      return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    void stop() throws Exception {
      if (process.isAlive()) {
        Files.writeString(releaseFile, "release");
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
          process.destroyForcibly();
          process.waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }
}
