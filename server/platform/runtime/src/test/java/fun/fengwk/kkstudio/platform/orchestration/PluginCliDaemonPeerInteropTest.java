package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCall;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.ImageInputTier;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonLeaseStore;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonRegistration;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonResourceTicketService;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentConfigSnapshot;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentServerSettings;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentSessionListener;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionCallHandler;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.GlobalStorageToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime.Lease;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.storage.dto.StoragePresignedUrlDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadPendingDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReadyDTO;
import fun.fengwk.kkstudio.platform.storage.dto.StorageUploadReserveRequestDTO;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Runs the real Go daemon execution peer and compiled kk-cli against Java plugin operations. */
@EnabledOnOs({OS.LINUX, OS.MAC})
class PluginCliDaemonPeerInteropTest {
  private static final EnvironmentId ENVIRONMENT = EnvironmentId.of(9007199254740993L);
  private static final UUID FILE_TOKEN = UUID.randomUUID();
  private static final UUID DEPLOYMENT_ID = UUID.fromString("b85bd4f5-1657-4949-9f3c-209e2c3cebd1");
  private static final UUID INSTANCE = UUID.fromString("33333333-3333-4333-8333-333333333333");
  private static final Long ACTOR = 468L;
  private static final Long OTHER_ACTOR = 585L;
  private static final Long EXECUTION_ID = 702L;
  private static final Long CONTROL_ID = 819L;
  private static final String REGISTRATION_TOKEN = "interop-registration-token";

  @TempDir Path workdir;

  @Test
  void goDaemonAndActualCliListAndCallOnlyTheAdmittedActorsPlugin() throws Exception {
    runInterop((name, command, server, ledger) -> buildGoArtifact(name, command));
  }

  private interface ArtifactBuilder {
    Path build(String name, List<String> command, HttpServer server, PluginTransferLedger ledger)
        throws Exception;
  }

  @Test
  void peerBuildFailureReleasesStorageAndStopsLedger() throws Exception {
    var failure = new IOException("peer build failed");
    var address = new AtomicReference<InetSocketAddress>();
    var cleanup = new AtomicReference<ScheduledExecutorService>();
    var attempted = new ArrayList<String>();
    assertSame(
        failure,
        assertThrows(
            IOException.class,
            () ->
                runInterop(
                    (name, command, server, ledger) -> {
                      attempted.add(name);
                      if (name.equals("kk-cli")) {
                        return workdir.resolve(name);
                      }
                      address.set(server.getAddress());
                      var field = PluginTransferLedger.class.getDeclaredField("cleanup");
                      field.setAccessible(true);
                      cleanup.set((ScheduledExecutorService) field.get(ledger));
                      throw failure;
                    })));
    assertEquals(List.of("kk-cli", "kk-cli-peer"), attempted);
    try (var rebound = new ServerSocket()) {
      rebound.bind(address.get());
      assertTrue(cleanup.get().isShutdown());
    }
  }

  private void runInterop(ArtifactBuilder builder) throws Exception {
    ObjectMapper json = new ObjectMapper();
    PluginCatalogRuntime catalog = mock(PluginCatalogRuntime.class);
    Lease lease = mock(Lease.class);
    PluginCatalogSnapshot snapshot = mock(PluginCatalogSnapshot.class);
    PluginTool ownedTool = mock(PluginTool.class);
    PluginTool failingTool = mock(PluginTool.class);
    PluginTool hiddenTool = mock(PluginTool.class);
    when(catalog.acquire(ACTOR, "owned-plugin")).thenReturn(lease);
    var actorDefaultLease = mock(Lease.class);
    var actorDefaultSnapshot = mock(PluginCatalogSnapshot.class);
    var otherLease = mock(Lease.class);
    var otherSnapshot = mock(PluginCatalogSnapshot.class);
    when(catalog.acquire(ACTOR, "hidden-plugin")).thenReturn(actorDefaultLease);
    when(actorDefaultLease.snapshot()).thenReturn(actorDefaultSnapshot);
    when(actorDefaultSnapshot.mcpService("hidden-plugin")).thenReturn(Optional.empty());
    when(catalog.acquire(OTHER_ACTOR, "hidden-plugin")).thenReturn(otherLease);
    when(otherLease.snapshot()).thenReturn(otherSnapshot);
    when(otherSnapshot.mcpService("hidden-plugin"))
        .thenReturn(
            Optional.of(new PluginCatalogSnapshot.McpService("Hidden", List.of(hiddenTool))));
    when(lease.snapshot()).thenReturn(snapshot);
    when(snapshot.configuredPlugins())
        .thenReturn(List.of(configured("owned-plugin", mock(PluginInstance.class))));
    when(snapshot.mcpService("owned-plugin"))
        .thenReturn(
            Optional.of(
                new PluginCatalogSnapshot.McpService("Owned", List.of(ownedTool, failingTool))));
    when(ownedTool.definition()).thenReturn(definition("echo"));
    when(failingTool.definition()).thenReturn(definition("fail"));
    when(failingTool.execute(any())).thenReturn(PluginTool.Result.failure("sign in again"));
    when(hiddenTool.definition()).thenReturn(definition("echo"));
    when(hiddenTool.execute(any()))
        .thenReturn(
            new PluginTool.Result(List.of(new TextResultContent("other-owner-result")), false));

    Long sessionId = 936L;
    String cwd = workdir.toRealPath().toString();
    var environments = mock(EnvironmentRepository.class);
    when(environments.getById(ENVIRONMENT.value())).thenReturn(new Environment());
    var admittedExecution =
        new ExecutionLookup.Execution(
            CONTROL_ID,
            ACTOR,
            sessionId,
            sessionId,
            nextId(),
            nextId(),
            ENVIRONMENT.value(),
            cwd,
            nextId());
    byte[] uploadContent = "uploaded input\n".getBytes(StandardCharsets.UTF_8);
    byte[] downloadContent = "downloaded artifact\n".getBytes(StandardCharsets.UTF_8);
    var uploadedContent = new AtomicReference<byte[]>();
    var uploadId = nextId();
    var failingUploadId = nextId();
    var blobId = nextId();
    String uploadDigest = sha256(uploadContent);
    String downloadDigest = sha256(downloadContent);
    var uploads = mock(StorageUploadService.class);
    var blobs = mock(StorageBlobManager.class);
    var refs = mock(SessionBlobRefManager.class);
    var grants = mock(StorageFileGrants.class);
    var storage =
        new PluginExecutionStorage(
            uploads,
            blobs,
            new GlobalStorageToolResultHistoryMaterializer(
                uploads, blobs, refs, mock(HarnessPlacementQuery.class), () -> 1 << 20, grants),
            grants);
    HttpServer storageServer = createObjectStorage(uploadedContent, downloadContent);
    PluginTransferLedger ledger;
    try (AutoCloseable stopStorage = () -> storageServer.stop(0);
        AutoCloseable stopLedger = (ledger = new PluginTransferLedger(storage))::stop) {
      storageServer.start();
      String storageUrl = "http://127.0.0.1:" + storageServer.getAddress().getPort();
      when(uploads.reserveStaged(any()))
          .thenAnswer(
              call -> {
                var request = call.<StorageUploadReserveRequestDTO>getArgument(0);
                assertEquals(uploadContent.length, request.getSizeBytes());
                assertEquals(uploadDigest, request.getSha256());
                assertEquals("text/plain", request.getMediaType());
                boolean valid = "upload.txt".equals(request.getFilename());
                return new StorageUploadPendingDTO(
                    (valid ? uploadId : failingUploadId).toString(),
                    StoragePresignedUrlDTO.builder()
                        .url(storageUrl + (valid ? "/upload" : "/bad-upload"))
                        .headers(Map.of("X-Signed", "yes"))
                        .build(),
                    null,
                    null,
                    null,
                    null,
                    null);
              });
      when(uploads.complete(uploadId))
          .thenAnswer(
              ignored -> {
                assertArrayEquals(uploadContent, uploadedContent.get());
                assertEquals(uploadDigest, sha256(uploadedContent.get()));
                return new StorageUploadReadyDTO(
                    uploadId.toString(), blobId.toString(), null, null, null, null, null);
              });
      when(uploads.complete(failingUploadId))
          .thenAnswer(
              ignored -> {
                assertFalse(uploadDigest.equals(sha256(uploadedContent.get())));
                throw new IllegalStateException("verification failed");
              });
      when(blobs.getBlob(blobId)).thenReturn(blob(blobId, uploadContent, uploadDigest));
      var outputId = nextId();
      when(grants.resolve(FILE_TOKEN)).thenReturn(Optional.of(outputId));
      when(blobs.getBlob(outputId)).thenReturn(blob(outputId, downloadContent, downloadDigest));
      when(blobs.presignOriginalUrl(outputId))
          .thenReturn(StoragePresignedUrlDTO.builder().url(storageUrl + "/download").build());
      when(ownedTool.execute(any()))
          .thenReturn(
              new PluginTool.Result(
                  List.of(
                      new TextResultContent("owner-plugin-result"),
                      new ResourceResultContent(
                          new ResourceRef(
                              ResourceRef.sessionResourceUri(FILE_TOKEN),
                              "text/plain",
                              "output.txt",
                              (long) downloadContent.length,
                              downloadDigest))),
                  false));
      PluginRegistry pluginRegistry = registry("owned-plugin", "hidden-plugin");
      var pluginCall =
          new PluginCallOperation(
              new PluginCallService(catalog, pluginRegistry, json, storage, ledger), json);
      ExecutionCallHandler calls =
          new ExecutionOperations(
              ExecutionTestRequests.grants("READ", "COLLABORATE"),
              id -> EXECUTION_ID.equals(id) ? Optional.of(admittedExecution) : Optional.empty(),
              List.of(
                  new PluginListOperation(
                      new PluginDiscoveryService(catalog, pluginRegistry, environments, null),
                      json),
                  pluginCall));
      var leaseStore = new FakeLeaseStore();
      var server = environmentServer(calls, leaseStore);
      Path cli = builder.build("kk-cli", List.of("go", "build"), storageServer, ledger);
      Path peerBinary =
          builder.build("kk-cli-peer", List.of("go", "test", "-c"), storageServer, ledger);

      try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        listener.setSoTimeout(10000);
        Path peerLog = workdir.resolve("peer.log");
        var peerBuilder =
            new ProcessBuilder(
                    peerBinary.toString(), "-test.v", "-test.run=^TestExecutionControlPeer$")
                .redirectErrorStream(true)
                .redirectOutput(peerLog.toFile());
        peerBuilder
            .environment()
            .put("KK_EXECUTION_TEST_CONTROL", "127.0.0.1:" + listener.getLocalPort());
        peerBuilder
            .environment()
            .put("KK_EXECUTION_TEST_ENVIRONMENT", ENVIRONMENT.value().toString());
        peerBuilder.environment().put("KK_EXECUTION_TEST_CLI", cli.toString());
        peerBuilder.environment().put("KK_EXECUTION_TEST_DEPLOYMENT_ID", DEPLOYMENT_ID.toString());
        Process peer = peerBuilder.start();
        try (var connection = listener.accept()) {
          connection.setSoTimeout(10000);
          var admission =
              assertInstanceOf(
                  DaemonAdmission.Admitted.class,
                  server.admit(
                      new DaemonRegistration(
                          ENVIRONMENT, REGISTRATION_TOKEN, INSTANCE, new byte[32], null),
                      () -> {}));
          var session = server.open(admission, controlChannel(connection), null);
          while (!session.isReady()) {
            receive(connection, session);
          }
          Files.writeString(workdir.resolve("value.txt"), "hello\nworld\n");
          Files.write(workdir.resolve("upload.txt"), uploadContent);
          Files.write(workdir.resolve("bad.txt"), uploadContent);
          String command =
              "set +e; "
                  + quote(cli.toString())
                  + " mcp list user:owned-plugin --all-parameters; list_status=$?; "
                  + quote(cli.toString())
                  + " mcp call user:owned-plugin --tool echo --value @value.txt --files @upload.txt; owner_status=$?; "
                  + quote(cli.toString())
                  + " mcp call user:owned-plugin --tool echo --value @value.txt --files @bad.txt; verify_status=$?; "
                  + quote(cli.toString())
                  + " mcp call user:hidden-plugin --tool echo --args '{}'; hidden_status=$?; "
                  + quote(cli.toString())
                  + " --json mcp call user:owned-plugin --tool fail --args '{}' 2> fail.json; fail_status=$?; "
                  + "printf '\\nPLUGIN_STATUS=%s,%s,%s,%s,%s\\n' \"$list_status\" \"$owner_status\" \"$verify_status\" \"$hidden_status\" \"$fail_status\"";
          var arguments =
              json.writeValueAsString(
                  Map.of("command", command, "workdir", workdir.toRealPath().toString()));
          var executionRequest =
              new EnvironmentCapabilityExecutionRequest(
                  EnvironmentCapabilityCatalog.require(EnvironmentCapabilityIds.PROCESS_EXEC),
                  new EnvironmentCapabilityCall(EXECUTION_ID.toString(), arguments),
                  Duration.ofSeconds(30),
                  null,
                  new EnvironmentCapabilityExecutionRequest.Execution(
                      EXECUTION_ID, CONTROL_ID, cwd),
                  null);
          // This framed-control fixture has no Mux capabilities stream; apply its selection
          // explicitly before invoking a capability.
          var capabilityApplication =
              CompletableFuture.supplyAsync(
                  () ->
                      session.applyCapabilities(
                          controlChannel(connection),
                          Set.of(EnvironmentCapabilityIds.PROCESS_EXEC.value())));
          assertTrue(
              leaseStore.capabilitiesApplied.await(10, TimeUnit.SECONDS),
              "daemon capability selection was not applied");
          var listenerResult = new RecordingResult();
          server.invoke(ENVIRONMENT, executionRequest, listenerResult);
          assertTrue(capabilityApplication.get(10, TimeUnit.SECONDS));
          while (listenerResult.completed.get() == null && listenerResult.error.get() == null) {
            receive(connection, session);
          }
          assertNull(listenerResult.error.get());
          var result = listenerResult.completed.get();
          assertNotNull(result);
          String output = text(result);
          assertTrue(output.contains("echo("), output);
          assertTrue(output.contains("owner-plugin-result"), output);
          assertTrue(output.contains("user:hidden-plugin"), output);
          assertTrue(output.contains("plugin file verification failed"), output);
          assertTrue(output.contains("tool operation is unavailable"), output);
          assertTrue(output.contains("PLUGIN_STATUS=0,0,1,1,1"), output);
          assertEquals(
              "{\"target\":\"user:owned-plugin\",\"tool\":\"fail\",\"issue\":\"sign in again\"}\n",
              Files.readString(workdir.resolve("fail.json")));
          Matcher tempPath =
              Pattern.compile("(/[^\\s\\\"']*plugin-download[^\\s\\\"']*)").matcher(output);
          assertTrue(tempPath.find(), output);
          Path downloaded = Path.of(tempPath.group(1));
          Path root =
              Path.of(cwd, ".kk-studio", "temp", DEPLOYMENT_ID.toString(), ENVIRONMENT.toString());
          assertTrue(downloaded.startsWith(root));
          assertEquals(root, downloaded.normalize().getParent().getParent());
          String entry = downloaded.getParent().getFileName().toString();
          assertEquals(entry, UUID.fromString(entry).toString());
          assertArrayEquals(downloadContent, Files.readAllBytes(downloaded));
          var request = ArgumentCaptor.forClass(PluginTool.Request.class);
          verify(ownedTool).execute(request.capture());
          verify(failingTool).execute(any());
          var requestArguments = json.readTree(request.getValue().argumentsJson());
          assertEquals("hello\nworld\n", requestArguments.get("value").asText());
          assertEquals(
              ResourceRef.blobUploadUri(uploadId), requestArguments.get("files").get(0).asText());
          assertFalse(output.contains(storageUrl), output);
          verify(uploads).delete(uploadId);
          verify(uploads).complete(uploadId);
          verify(uploads).complete(failingUploadId);
          verify(uploads).delete(failingUploadId);
          verify(grants).resolve(FILE_TOKEN);
          assertEquals(sessionId, request.getValue().sessionId());
          assertTrue(request.getValue().operationId().length() > 0);
          verify(hiddenTool, never()).execute(any());
          verify(snapshot, never()).mcpService("hidden-plugin");
          verify(catalog, never()).acquire(ACTOR);
          verify(catalog, atLeastOnce()).acquire(ACTOR, "owned-plugin");
          verify(catalog).acquire(ACTOR, "hidden-plugin");
          verify(catalog, never()).acquire(OTHER_ACTOR);
          verify(catalog, never()).acquire(OTHER_ACTOR, "hidden-plugin");
          server.drain();
          assertTrue(peer.waitFor(10, TimeUnit.SECONDS), "Go daemon execution peer did not exit");
          assertEquals(0, peer.exitValue(), Files.readString(peerLog));
        } finally {
          if (peer.isAlive()) {
            peer.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
          }
          server.drain();
        }
      }
    }
  }

  private EnvironmentDaemonServer environmentServer(
      ExecutionCallHandler calls, FakeLeaseStore leaseStore) {
    var configuration = DaemonConfiguration.newBuilder().setBashExecutable("/bin/bash").build();
    return new EnvironmentDaemonServer(
        leaseStore,
        environment -> Optional.of(new EnvironmentConfigSnapshot(0, configuration, Map.of())),
        new EnvironmentSessionListener() {
          @Override
          public void onEnvironmentReady(EnvironmentId environmentId) {}
        },
        (environmentId, result) -> {},
        mock(DaemonResourceTicketService.class),
        () ->
            new EnvironmentServerSettings(
                Duration.ofSeconds(60), 16L * 1024 * 1024, ImageInputTier.P720),
        Runnable::run,
        (environmentId, invocationId) -> false,
        Clock.systemUTC(),
        calls,
        (execution, control, environment) -> false);
  }

  private Path buildGoArtifact(String name, List<String> goCommand)
      throws IOException, InterruptedException {
    Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("environment/cmd/kk-cli"))) {
      root = root.getParent();
    }
    if (root == null) {
      throw new IOException("could not locate environment/cmd/kk-cli from test working directory");
    }
    Path source = root.resolve("environment/cmd/kk-cli");
    Path output = workdir.resolve(name);
    Path log = workdir.resolve(name + ".build.log");
    var command = new ArrayList<>(goCommand);
    command.addAll(List.of("-o", output.toString(), "."));
    var builder =
        new ProcessBuilder(command)
            .directory(source.toFile())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
    builder.environment().put("CGO_ENABLED", "0");
    Process process = builder.start();
    try {
      if (!process.waitFor(2, TimeUnit.MINUTES) || process.exitValue() != 0) {
        throw new IOException("could not build Go interop artifact: " + Files.readString(log));
      }
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
      }
    }
    return output;
  }

  private static void receive(Socket socket, DaemonSession session) throws IOException {
    byte[] payload = MuxMessages.read(socket.getInputStream(), ControlFraming.MAX_MESSAGE_BYTES);
    if (payload == null) {
      throw new EOFException();
    }
    Envelope envelope = ControlProtocolCodec.decodeBinary(payload);
    assertNotNull(envelope, "Go peer closed the control stream");
    session.receive(envelope);
  }

  private static DaemonControlChannel controlChannel(Socket socket) {
    return new DaemonControlChannel() {
      @Override
      public synchronized DaemonOfferResult offer(Envelope envelope) {
        if (socket.isClosed()) {
          return DaemonOfferResult.CLOSED;
        }
        try {
          socket.getOutputStream().write(ControlProtocolCodec.encodeFrame(envelope));
          return DaemonOfferResult.ACCEPTED;
        } catch (IOException error) {
          throw new UncheckedIOException(error);
        }
      }

      @Override
      public void drain() {
        close();
      }

      @Override
      public void closeAfterFlush() {
        close();
      }

      @Override
      public void close() {
        try {
          socket.close();
        } catch (IOException error) {
          throw new UncheckedIOException(error);
        }
      }
    };
  }

  private static HttpServer createObjectStorage(
      AtomicReference<byte[]> uploaded, byte[] downloadContent) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/upload",
        exchange -> {
          if (!"PUT".equals(exchange.getRequestMethod())
              || !"yes".equals(exchange.getRequestHeaders().getFirst("X-Signed"))) {
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
            return;
          }
          uploaded.set(exchange.getRequestBody().readAllBytes());
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.createContext(
        "/bad-upload",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          uploaded.set(new byte[] {1, 2, 3});
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.createContext(
        "/download",
        exchange -> {
          exchange.sendResponseHeaders(200, downloadContent.length);
          exchange.getResponseBody().write(downloadContent);
          exchange.close();
        });
    return server;
  }

  private static StorageBlob blob(Long id, byte[] bytes, String digest) {
    var blob = new StorageBlob();
    blob.setId(id);
    blob.setSizeBytes(bytes.length);
    blob.setSha256(digest);
    blob.setMediaType("text/plain");
    blob.setRefCount(1);
    return blob;
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException error) {
      throw new AssertionError(error);
    }
  }

  private static PluginRegistry registry(String... pluginIds) {
    List<Plugin> registrations =
        Arrays.stream(pluginIds)
            .map(
                pluginId -> {
                  Plugin plugin = mock(Plugin.class);
                  when(plugin.descriptor())
                      .thenReturn(new PluginDescriptor(pluginId, "Plugin", "1"));
                  return plugin;
                })
            .toList();
    return new PluginRegistry(registrations);
  }

  private static PluginTool.Definition definition(String name) {
    return new PluginTool.Definition(
        name,
        "Echo a value",
        new InputSchema(
            "Arguments",
            Map.of(
                "value", new StringSchema("Value"),
                "files", new ArraySchema("Files", new StringSchema("File"))),
            Set.of(),
            false),
        Set.of("files"));
  }

  private static PluginCatalogSnapshot.ConfiguredPlugin configured(
      String pluginId, PluginInstance instance) {
    return new PluginCatalogSnapshot.ConfiguredPlugin(
        new PluginDescriptor(pluginId, "Plugin", "1"),
        new PluginConfig(1, "{}"),
        instance,
        mock(PluginCredentialAccess.class));
  }

  private static String text(EnvironmentCapabilityResult result) {
    StringBuilder output = new StringBuilder();
    for (var content : result.contents()) {
      if (content instanceof TextResultContent text) {
        output.append(text.text());
      }
    }
    return output.toString();
  }

  private static String quote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  private static final class RecordingResult implements EnvironmentCapabilityExecutionListener {
    private final AtomicReference<EnvironmentCapabilityResult> completed = new AtomicReference<>();
    private final AtomicReference<Throwable> error = new AtomicReference<>();

    @Override
    public void onComplete(EnvironmentCapabilityResult result) {
      completed.set(result);
    }

    @Override
    public void onError(Throwable failure) {
      error.set(failure);
    }

    @Override
    public void onExitConfirmed() {}
  }

  private static final class FakeLeaseStore implements DaemonLeaseStore {
    private final UUID leaseToken = UUID.randomUUID();
    private final UUID routeGeneration = UUID.randomUUID();
    private final CountDownLatch capabilitiesApplied = new CountDownLatch(1);

    @Override
    public Optional<UUID> routeGeneration(EnvironmentId environmentId) {
      return Optional.empty();
    }

    @Override
    public LeaseBindResult tryAcquire(
        EnvironmentId environmentId,
        String registrationToken,
        UUID daemonInstanceId,
        byte[] daemonPublicKey,
        UUID expectedGeneration,
        Duration leaseDuration) {
      return new LeaseBindResult.Acquired(leaseToken, routeGeneration);
    }

    @Override
    public boolean markReady(
        EnvironmentId environmentId,
        UUID leaseToken,
        DaemonReadyMetadata readyMetadata,
        Duration leaseDuration) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean heartbeat(EnvironmentId environmentId, UUID leaseToken, Duration leaseDuration) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean runtimeStatusChanged(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean updateNegotiatedCapabilities(
        EnvironmentId environmentId, UUID leaseToken, Set<String> enabledCapabilities) {
      boolean acquired = this.leaseToken.equals(leaseToken);
      if (acquired) {
        capabilitiesApplied.countDown();
      }
      return acquired;
    }

    @Override
    public boolean clearNegotiatedCapabilities(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean updateCapabilityConfigurationProblems(
        EnvironmentId environmentId,
        UUID leaseToken,
        List<DaemonCapabilityConfigurationStatus> capabilityStatuses) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean release(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean holdsReadyLease(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }

    @Override
    public boolean hasActiveLeaseToken(EnvironmentId environmentId, UUID leaseToken) {
      return this.leaseToken.equals(leaseToken);
    }
  }
}
