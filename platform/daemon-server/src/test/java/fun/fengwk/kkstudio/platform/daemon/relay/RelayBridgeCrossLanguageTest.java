package fun.fengwk.kkstudio.platform.daemon.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@EnabledIfEnvironmentVariable(named = "KK_RELAY_CROSS_LANGUAGE", matches = "1")
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RelayBridgeCrossLanguageTest {
  private static final String READY_PREFIX = "READY|";
  private static final Duration IO_TIMEOUT = Duration.ofSeconds(20);

  @Test
  void productionGoOpenRelayAndHandlerExchangeFileBytesThroughJavaStudioBridge(
      @TempDir Path tempDir) throws Exception {
    Path repository = repositoryRoot();
    Path daemonDirectory = repository.resolve("daemon");
    Path binary = tempDir.resolve("relay-peer.test");
    compileGoTestBinary(daemonDirectory, binary);

    try (ServerSocket sourceListener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      sourceListener.setSoTimeout(15_000);
      String sourceAddress = "127.0.0.1:" + sourceListener.getLocalPort();
      ProcessBuilder goBuilder =
          new ProcessBuilder(
                  binary.toString(), "-test.run=^TestRelayCrossLanguageFileProbe$", "-test.v")
              .directory(daemonDirectory.toFile())
              .redirectErrorStream(true);
      goBuilder.environment().put("KK_RELAY_SOURCE_ADDR", sourceAddress);
      Process go = goBuilder.start();
      go.getOutputStream().close();
      try {
        BufferedReader output =
            new BufferedReader(new InputStreamReader(go.getInputStream(), StandardCharsets.UTF_8));
        String readyLine = awaitReadyLine(output, go);
        String[] ready = readyLine.substring(READY_PREFIX.length()).split("\\|", -1);
        assertEquals(6, ready.length, "Go relay probe READY fields");
        String targetAddress = ready[0];
        String targetPublicKey = ready[1];
        String sourcePublicKey = ready[2];
        UUID environmentId = UUID.fromString(ready[3]);
        UUID instanceId = UUID.fromString(ready[4]);
        UUID generation = UUID.fromString(ready[5]);

        try (Socket targetSocket = connect(targetAddress)) {
          MuxSession target = MuxSession.plaintext(carrier(targetSocket), true);
          try (Socket sourceSocket = sourceListener.accept()) {
            MuxSession sourcePeer = MuxSession.plaintext(carrier(sourceSocket), false);
            RelayTickets.Daemon targetIdentity =
                new Daemon(environmentId, instanceId, generation, targetPublicKey);
            RelayConnections connections = new RelayConnections();
            Runnable unregister = connections.register(targetIdentity, target, () -> true);
            try {
              MuxStream sourceRelay = sourcePeer.accept();
              assertEquals("relay", sourceRelay.name());
              String sourceOpen = new String(sourceRelay.parameters(), StandardCharsets.UTF_8);
              String ticketRef = jsonString(sourceOpen, "ticketRef");
              assertNotNull(ticketRef);
              sourceRelay.acknowledge(new byte[0]);

              byte[] targetRequest =
                  targetRequest(
                      ticketRef,
                      sourcePublicKey,
                      environmentId,
                      instanceId,
                      generation,
                      targetPublicKey);
              MuxStream targetRelay = connections.open(targetIdentity, targetRequest);
              assertNotNull(targetRelay, "registered target connection is ready");
              targetRelay.awaitAcknowledgment();

              CompletableFuture<Void> bridgeDone =
                  CompletableFuture.runAsync(() -> RelayBridge.run(sourceRelay, targetRelay));
              assertTrue(
                  go.waitFor(IO_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                  "Go test process did not finish the FILE probe");
              assertEquals(0, go.exitValue(), "Go FILE probe process failed");
              bridgeDone.get(IO_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } finally {
              unregister.run();
              target.close();
              sourcePeer.close();
            }
          }
        }
      } finally {
        if (go.isAlive()) {
          go.destroyForcibly();
          go.waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  @Test
  void productionBrowserOpenRelayExchangesFileBytesWithGoThroughJavaStudioBridge(
      @TempDir Path tempDir) throws Exception {
    Path repository = repositoryRoot();
    Path daemonDirectory = repository.resolve("daemon");
    Path frontendDirectory = repository.resolve("frontend");
    Path binary = tempDir.resolve("relay-peer.test");
    compileGoTestBinary(daemonDirectory, binary);

    try (ServerSocket sourceListener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      sourceListener.setSoTimeout(20_000);
      ProcessBuilder goBuilder =
          new ProcessBuilder(
                  binary.toString(), "-test.run=^TestRelayCrossLanguageFileProbe$", "-test.v")
              .directory(daemonDirectory.toFile())
              .redirectErrorStream(true);
      goBuilder.environment().put("KK_RELAY_TARGET_ONLY", "1");
      Process go = goBuilder.start();
      go.getOutputStream().close();
      Process browser = null;
      MuxSession target = null;
      Runnable unregister = () -> {};
      try {
        BufferedReader goOutput =
            new BufferedReader(new InputStreamReader(go.getInputStream(), StandardCharsets.UTF_8));
        String[] ready =
            awaitReadyLine(goOutput, go).substring(READY_PREFIX.length()).split("\\|", -1);
        assertEquals(6, ready.length, "Go target READY fields");
        String targetPublicKey = ready[1];
        UUID environmentId = UUID.fromString(ready[3]);
        UUID instanceId = UUID.fromString(ready[4]);
        UUID generation = UUID.fromString(ready[5]);

        try (Socket targetSocket = connect(ready[0])) {
          target = MuxSession.plaintext(carrier(targetSocket), true);
          RelayTickets.Daemon targetIdentity =
              new Daemon(environmentId, instanceId, generation, targetPublicKey);
          RelayConnections connections = new RelayConnections();
          unregister = connections.register(targetIdentity, target, () -> true);

          byte[] ticket = new byte[32];
          Arrays.fill(ticket, (byte) 0x53);
          String ticketText = RelayTickets.encode(ticket);
          String ticketRef = ticketReference(ticket);
          ProcessBuilder browserBuilder =
              new ProcessBuilder(
                      "npm",
                      "--prefix",
                      frontendDirectory.toString(),
                      "test",
                      "--",
                      "src/platform/mux/relay.studio.interop.test.ts")
                  .directory(repository.toFile())
                  .redirectErrorStream(true);
          browserBuilder.environment().put("KK_RELAY_STUDIO_INTEROP", "1");
          browserBuilder
              .environment()
              .put("KK_RELAY_STUDIO_SOURCE_ADDR", "127.0.0.1:" + sourceListener.getLocalPort());
          browserBuilder.environment().put("KK_RELAY_STUDIO_TICKET", ticketText);
          browserBuilder.environment().put("KK_RELAY_STUDIO_TICKET_REF", ticketRef);
          browserBuilder
              .environment()
              .put("KK_RELAY_STUDIO_TARGET_ENVIRONMENT_ID", environmentId.toString());
          browserBuilder
              .environment()
              .put("KK_RELAY_STUDIO_TARGET_INSTANCE_ID", instanceId.toString());
          browserBuilder
              .environment()
              .put("KK_RELAY_STUDIO_TARGET_GENERATION", generation.toString());
          browserBuilder.environment().put("KK_RELAY_STUDIO_TARGET_PUBLIC_KEY", targetPublicKey);
          browser = browserBuilder.start();
          browser.getOutputStream().close();
          CompletableFuture<byte[]> browserOutput = readProcessOutput(browser);

          try (Socket browserSocket = sourceListener.accept()) {
            browserSocket.setSoTimeout(15_000);
            String sourcePublicKey = readLine(browserSocket.getInputStream());
            assertTrue(sourcePublicKey.matches("[A-Za-z0-9_-]{43}"), "browser relay public key");
            MuxSession browserPeer = MuxSession.plaintext(carrier(browserSocket), false);
            try {
              MuxStream sourceRelay = browserPeer.accept();
              assertEquals("relay", sourceRelay.name());
              String sourceOpen = new String(sourceRelay.parameters(), StandardCharsets.UTF_8);
              assertEquals(ticketRef, jsonString(sourceOpen, "ticketRef"));
              sourceRelay.acknowledge(new byte[0]);
              MuxStream targetRelay =
                  connections.open(
                      targetIdentity,
                      targetRequest(
                          ticketRef,
                          sourcePublicKey,
                          environmentId,
                          instanceId,
                          generation,
                          targetPublicKey));
              assertNotNull(targetRelay, "registered target connection is ready");
              targetRelay.awaitAcknowledgment();

              CompletableFuture<Void> bridgeDone =
                  CompletableFuture.runAsync(() -> RelayBridge.run(sourceRelay, targetRelay));
              assertTrue(
                  browser.waitFor(45, TimeUnit.SECONDS),
                  "TypeScript browser relay test did not finish");
              String diagnostics =
                  new String(browserOutput.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
              assertEquals(
                  0,
                  browser.exitValue(),
                  "TypeScript browser relay test failed (Go alive="
                      + go.isAlive()
                      + "):\n"
                      + diagnostics);
              bridgeDone.get(IO_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
              assertTrue(
                  go.waitFor(IO_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                  "Go responder did not finish");
              assertEquals(0, go.exitValue(), "Go responder test failed");
            } finally {
              browserPeer.close();
            }
          }
        }
      } finally {
        unregister.run();
        if (target != null) {
          target.close();
        }
        if (browser != null && browser.isAlive()) {
          browser.destroyForcibly();
          browser.waitFor(5, TimeUnit.SECONDS);
        }
        if (go.isAlive()) {
          go.destroyForcibly();
          go.waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  private static byte[] targetRequest(
      String ticketRef,
      String sourcePublicKey,
      UUID environmentId,
      UUID instanceId,
      UUID generation,
      String targetPublicKey) {
    return ("{\"ticketRef\":\""
            + ticketRef
            + "\",\"sourceKey\":\""
            + sourcePublicKey
            + "\",\"target\":{\"environmentId\":\""
            + environmentId
            + "\",\"instanceId\":\""
            + instanceId
            + "\",\"generation\":\""
            + generation
            + "\",\"publicKey\":\""
            + targetPublicKey
            + "\"},\"operation\":\"FILE\",\"expiresAt\":"
            + (System.currentTimeMillis() + 20_000)
            + "}")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static String ticketReference(byte[] ticket) throws Exception {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(ticket));
  }

  private static CompletableFuture<byte[]> readProcessOutput(Process process) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            return process.getInputStream().readAllBytes();
          } catch (IOException failure) {
            throw new IllegalStateException(failure);
          }
        });
  }

  private static String readLine(InputStream input) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    int next;
    while ((next = input.read()) != -1 && next != '\n') {
      if (bytes.size() >= 128) {
        throw new IOException("relay registration line is too long");
      }
      bytes.write(next);
    }
    if (next == -1) {
      throw new IOException("relay client disconnected before registration line");
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  private static Path repositoryRoot() throws IOException {
    for (Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        current != null;
        current = current.getParent()) {
      if (Files.isRegularFile(current.resolve("daemon/go.mod"))) {
        return current;
      }
    }
    throw new IOException("cannot locate repository root containing daemon/go.mod");
  }

  private static void compileGoTestBinary(Path daemonDirectory, Path binary) throws Exception {
    ProcessBuilder builder =
        new ProcessBuilder("go", "test", "-c", "-o", binary.toString(), "./internal/transport")
            .directory(daemonDirectory.toFile())
            .redirectErrorStream(true);
    builder.environment().put("CGO_ENABLED", "0");
    Process build = builder.start();
    build.getOutputStream().close();
    CompletableFuture<byte[]> output =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return build.getInputStream().readAllBytes();
              } catch (IOException failure) {
                throw new IllegalStateException(failure);
              }
            });
    if (!build.waitFor(90, TimeUnit.SECONDS)) {
      build.destroyForcibly();
      throw new IOException("timed out compiling Go relay test binary");
    }
    String diagnostics = new String(output.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
    assertEquals(0, build.exitValue(), "go test -c failed:\n" + diagnostics);
    assertTrue(Files.isRegularFile(binary), "Go test binary was not produced");
  }

  private static String awaitReadyLine(BufferedReader output, Process process) throws Exception {
    CompletableFuture<String> ready =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                String line;
                while ((line = output.readLine()) != null) {
                  if (line.startsWith(READY_PREFIX)) {
                    return line;
                  }
                }
                return null;
              } catch (IOException failure) {
                throw new IllegalStateException(failure);
              }
            });
    String line;
    try {
      line = ready.get(30, TimeUnit.SECONDS);
    } catch (Exception failure) {
      if (!process.isAlive()) {
        throw new IOException(
            "Go relay probe exited before READY (status " + process.exitValue() + ")", failure);
      }
      throw failure;
    }
    assertNotNull(line, "Go relay probe did not publish READY");
    return line;
  }

  private static String jsonString(String json, String field) {
    String key = "\"" + field + "\":\"";
    int start = json.indexOf(key);
    if (start < 0) {
      throw new AssertionError("missing " + field + " in Go OPEN parameters: " + json);
    }
    start += key.length();
    int end = json.indexOf('"', start);
    if (end < 0) {
      throw new AssertionError("malformed " + field + " in Go OPEN parameters: " + json);
    }
    return json.substring(start, end);
  }

  private static Socket connect(String address) throws IOException {
    int separator = address.lastIndexOf(':');
    Socket socket = new Socket();
    socket.connect(
        new InetSocketAddress(
            address.substring(0, separator), Integer.parseInt(address.substring(separator + 1))),
        5_000);
    return socket;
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
