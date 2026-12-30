package fun.fengwk.kkstudio.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Cross-language tests; MUX_INTEROP_PEER names the separately built Go peer. */
@EnabledIfEnvironmentVariable(named = "MUX_INTEROP_PEER", matches = ".+")
@Timeout(value = 45, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxInteropTest {
  private static final byte[] AUTH = "interop-auth".getBytes(StandardCharsets.UTF_8);
  private static final byte[] ACK = "interop-ack".getBytes(StandardCharsets.UTF_8);
  private static final byte[] EMPTY = new byte[0];
  private static final int TRANSFER_SIZE = 1_300_123;

  @Test
  void noiseJavaInitiatorInteroperatesWithGoResponder() throws Exception {
    runNoise(true);
  }

  @Test
  void noiseJavaResponderInteroperatesWithGoInitiator() throws Exception {
    runNoise(false);
  }

  @Test
  void goControlCommandsExerciseReverseOpenResetAndGoAwayCutoff() throws Exception {
    String peerPath = peerPath();
    try (Peer peer = new Peer(peerPath, "responder", "plain");
        MuxSession session = MuxSession.plaintext(peer, true)) {
      MuxStream control = session.open("control", 0, EMPTY);
      control.awaitAcknowledgment();
      MuxStream reset = session.open("reset", 1, EMPTY);
      reset.awaitAcknowledgment();

      command(control, "open");
      MuxStream reverse = session.accept();
      assertEquals("echo", reverse.name());
      reverse.acknowledge(EMPTY);
      reverse.output().write("reverse-echo".getBytes(StandardCharsets.UTF_8));
      reverse.output().close();
      assertArrayEquals(
          "reverse-echo".getBytes(StandardCharsets.UTF_8), reverse.input().readAllBytes());

      command(control, "reset");
      MuxException resetError = assertThrows(MuxException.class, () -> reset.input().read());
      assertEquals(MuxException.CANCEL, resetError.code());
      assertEquals("", resetError.getMessage());

      MuxStream accepted = session.open("echo", 1, EMPTY);
      accepted.awaitAcknowledgment();
      byte[] first = "accepted-before-cutoff".getBytes(StandardCharsets.UTF_8);
      accepted.output().write(first);
      assertArrayEquals(first, accepted.input().readNBytes(first.length));
      MuxStream pending = session.open("pending", 1, EMPTY);
      command(control, "goaway");
      MuxException refused = assertThrows(MuxException.class, pending::awaitAcknowledgment);
      assertEquals(MuxException.REFUSED_STREAM, refused.code());
      MuxException cutoff =
          assertThrows(MuxException.class, () -> session.open("after-cutoff", 1, EMPTY));
      assertEquals(MuxException.REFUSED_STREAM, cutoff.code());
      byte[] last = "accepted-stream-drains".getBytes(StandardCharsets.UTF_8);
      accepted.output().write(last);
      assertArrayEquals(last, accepted.input().readNBytes(last.length));
      accepted.output().close();
      assertEquals(-1, accepted.input().read());
      control.output().close();
      assertEquals(-1, control.input().read());
    }
  }

  @Test
  void plaintextProfileInteroperatesWithGo() throws Exception {
    String peerPath = peerPath();
    try (Peer peer = new Peer(peerPath, "responder", "plain");
        MuxSession session = MuxSession.plaintext(peer, true)) {
      assertArrayEquals(EMPTY, session.awaitReady());
      echo(session, Frame.MAX_DATA);
      echo(session, 32771);
    }
  }

  @Test
  void relayCarriesNestedNoiseAndOuterSessionSurvivesInnerClose() throws Exception {
    String peerPath = peerPath();
    try (Peer peer = new Peer(peerPath, "responder", "plain");
        MuxSession outer = MuxSession.plaintext(peer, true)) {
      MuxStream relay = outer.open("relay", 1, EMPTY);
      assertArrayEquals(EMPTY, relay.awaitAcknowledgment());
      PrivateKey local = staticKey(1);
      PrivateKey remote = staticKey(2);
      try (MuxSession inner =
          MuxSession.initiateNoise(relay, local, NoiseIk.publicKey(remote), AUTH)) {
        assertArrayEquals(ACK, inner.awaitReady());
        echo(inner, TRANSFER_SIZE);
      }
      echo(outer, TRANSFER_SIZE);
    }
  }

  private static void runNoise(boolean javaInitiator) throws Exception {
    String peerPath = peerPath();
    String peerRole = javaInitiator ? "responder" : "initiator";
    try (Peer peer = new Peer(peerPath, peerRole, "noise")) {
      PrivateKey local = staticKey(javaInitiator ? 1 : 2);
      PrivateKey remote = staticKey(javaInitiator ? 2 : 1);
      MuxSession session =
          javaInitiator
              ? MuxSession.initiateNoise(peer, local, NoiseIk.publicKey(remote), AUTH)
              : MuxSession.respondNoise(peer, local);
      try (session) {
        if (javaInitiator) {
          assertArrayEquals(ACK, session.awaitReady());
        } else {
          MuxSession.AuthRequest request = session.awaitAuthentication();
          assertArrayEquals(NoiseIk.publicKey(remote), request.peerStatic());
          assertArrayEquals(AUTH, request.payload());
          session.authenticate(ACK);
          assertArrayEquals(ACK, session.awaitReady());
        }
        echo(session, TRANSFER_SIZE);
      }
    }
  }

  private static void command(MuxStream control, String command) throws IOException {
    control.output().write((command + "\n").getBytes(StandardCharsets.US_ASCII));
  }

  private static void echo(MuxSession session, int size) throws Exception {
    byte[] payload = new byte[size];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) ((i * 31 + 7) & 0xff);
    }
    MuxStream stream = session.open("echo", 1, EMPTY);
    assertArrayEquals(EMPTY, stream.awaitAcknowledgment());
    FutureTask<Void> sending =
        new FutureTask<>(
            () -> {
              stream.output().write(payload);
              stream.output().close();
              return null;
            });
    Thread.startVirtualThread(sending);
    byte[] echoed = stream.input().readAllBytes();
    sending.get(20, TimeUnit.SECONDS);
    assertArrayEquals(payload, echoed, "Go must echo all data and FIN after EOF");
  }

  private static String peerPath() {
    String path = System.getenv("MUX_INTEROP_PEER");
    if (!Path.of(path).isAbsolute()) {
      throw new IllegalStateException("MUX_INTEROP_PEER must be an absolute executable path");
    }
    return path;
  }

  private static PrivateKey staticKey(int value) throws GeneralSecurityException {
    byte[] raw = new byte[32];
    Arrays.fill(raw, (byte) value);
    return KeyFactory.getInstance("X25519")
        .generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, raw));
  }

  static final class Peer implements MuxTransport {
    private final Process process;
    final Thread watchdog;
    private final InputStream input;
    private final OutputStream output;

    Peer(String executable, String role, String profile) throws IOException {
      this(
          new ProcessBuilder(executable, role, profile)
              .redirectError(ProcessBuilder.Redirect.INHERIT)
              .start());
    }

    Peer(Process process) {
      this.process = process;
      input = process.getInputStream();
      output = process.getOutputStream();
      watchdog =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      if (!process.waitFor(40, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                      }
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                  });
    }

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
      try (input;
          Closeable cleanup = this::stop) {
        output.close();
      }
    }

    private void stop() throws IOException {
      try {
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
          process.destroy();
          if (!process.waitFor(1, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(1, TimeUnit.SECONDS);
          }
        }
      } catch (InterruptedException e) {
        process.destroyForcibly();
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while stopping Go Mux peer", e);
      } finally {
        watchdog.interrupt();
      }
    }
  }
}
