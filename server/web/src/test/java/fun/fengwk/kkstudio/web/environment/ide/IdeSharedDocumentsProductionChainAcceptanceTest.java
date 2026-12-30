package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Production IDE acceptance for a packaged runtime with the shared text editor enabled. */
@EnabledIfSystemProperty(
    named = IdeProductionChainSupport.CODE_SERVER_RELEASE_PROPERTY,
    matches = ".*")
class IdeSharedDocumentsProductionChainAcceptanceTest extends IdeProductionChainSupport {

  @Autowired private IdeGatewayOrigins origins;

  @Test
  void sharesSavesAndRecoversDirtyTextAcrossDaemonRestart() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    assertPackagedDiffAssetServed();
    browserTempDir = Files.createTempDirectory("kk-ide-shared-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    Path file = workspace.resolve("shared-draft.txt");
    Path state = daemon.ideDocumentStoreState();
    byte[] original = "\ufeffbase\nlast\n".getBytes(StandardCharsets.UTF_8);
    byte[] firstSave = "\ufeffAbase\nlast\n".getBytes(StandardCharsets.UTF_8);
    Files.write(file, original);
    daemon.writeUserSettings(
        """
        {"files.autoSave":"off","workbench.startupEditor":"none"}
        """);

    String eventUrl = webSocketUrl(ClientWebSocketHandler.PATH);
    Workbench first;
    Workbench second;
    byte[] retainedState;
    try (EventChannel firstEvents = connectEventChannel(eventUrl);
        EventChannel secondEvents = connectEventChannel(eventUrl)) {
      first = openWorkbench(firstEvents, environmentId, workspace, playwright);
      second = openWorkbench(secondEvents, environmentId, workspace, playwright);
      assertFalse(first.workspacePath().isBlank(), "first managed workspace is required");
      assertFalse(second.workspacePath().isBlank(), "second managed workspace is required");
      assertNotEquals(
          first.workspacePath(), second.workspacePath(), "workspace files are view-local");
      assertEquals(1, daemon.codeServerProcesses().size(), "both views share one managed server");

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(first.configuration());
      browserDriver.send(second.configuration());
      browserDriver.await("shared-editors-ready");
      // Opening and editing must use the Daemon's document store, not native VS Code backup.
      byte[] cleanState = Files.readAllBytes(state);
      browserDriver.proceed();
      browserDriver.await("shared-draft-dirty");
      assertArrayEquals(original, Files.readAllBytes(file), "shared Dirty must not write to disk");
      assertFalse(
          Arrays.equals(cleanState, Files.readAllBytes(state)),
          "the Go Daemon must persist the shared edit before it becomes visible to the peer");

      browserDriver.proceed();
      browserDriver.await("shared-document-saved");
      assertArrayEquals(
          firstSave,
          Files.readAllBytes(file),
          "explicit peer save must write the shared text with the original BOM and newlines");
      byte[] savedState = Files.readAllBytes(state);
      browserDriver.proceed();
      browserDriver.await("shared-recovery-draft-dirty");
      retainedState = Files.readAllBytes(state);
      assertFalse(Arrays.equals(savedState, retainedState), "the second edit must be persisted");
      assertArrayEquals(firstSave, Files.readAllBytes(file), "the second edit must not reach disk");
      // The first workbench only received this edit from the Daemon. Close its dirty view
      // normally, without pre-closing the editor, discarding the view, or answering a prompt.
      postJson(
          "/api/ide/environments/" + environmentId + "/views/" + first.viewId() + "/close",
          """
          {"browserSessionId":"%s","bindingEpoch":"%s","expectedDaemonInstanceId":"%s","discard":false}
          """
              .formatted(first.browserSessionId(), first.bindingEpoch(), first.daemonInstanceId()),
          204);
      awaitViewReleased(environmentId, first.viewId(), Duration.ofSeconds(10));
      browserDriver.proceed();
      browserDriver.await("shared-old-workbenches-closed");
    }

    assertArrayEquals(
        retainedState, Files.readAllBytes(state), "closing views must keep the draft");
    daemon.restartPreservingData();
    awaitReady(environmentId, null, 0);
    assertEquals(0, daemon.codeServerProcesses().size(), "recovery must start without code-server");
    assertArrayEquals(retainedState, Files.readAllBytes(state), "restart must use the same store");
    try (EventChannel recoveredEvents = connectEventChannel(eventUrl)) {
      Workbench recovered = openWorkbench(recoveredEvents, environmentId, workspace, playwright);
      assertNotEquals(
          first.daemonInstanceId(), recovered.daemonInstanceId(), "expected new Daemon");
      assertNotEquals(first.workspacePath(), recovered.workspacePath());
      assertNotEquals(second.workspacePath(), recovered.workspacePath());
      browserDriver.send(recovered.configuration());
      browserDriver.await("shared-recovered-dirty");
      assertArrayEquals(firstSave, Files.readAllBytes(file), "reopening must not save the draft");
      browserDriver.proceed();
      browserDriver.await("shared-recovered-saved");
      assertArrayEquals(
          "\ufeffBAbase\nlast\n".getBytes(StandardCharsets.UTF_8),
          Files.readAllBytes(file),
          "saving the recovered draft must preserve BOM and newlines");
      browserDriver.await("done");
      browserDriver.finish();
    }
  }

  private void assertPackagedDiffAssetServed() throws Exception {
    String asset = "/lib/vscode/node_modules/@vscode/diff/dist/index.js";
    Path release = Path.of(System.getProperty(CODE_SERVER_RELEASE_PROPERTY));
    byte[] expected = Files.readAllBytes(release.resolve(asset.substring(1)));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(ideOrigin() + origins.staticBase() + asset))
            .timeout(Duration.ofSeconds(10))
            .build();
    try (HttpClient http = HttpClient.newHttpClient()) {
      HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, response.statusCode(), "Studio must serve the native diff module");
      assertArrayEquals(expected, response.body(), "Studio must serve the packaged browser asset");
    }
  }

  private Workbench openWorkbench(
      EventChannel events, String environmentId, Path workspace, Path playwright) throws Exception {
    EventIdentity identity = events.awaitConnected();
    UUID browserSession = UUID.randomUUID();
    UUID view = UUID.randomUUID();
    UUID claim = UUID.randomUUID();
    BrowserRelayIdentity relay = newBrowserRelayIdentity();
    events.registerUsage(
        browserSession,
        1L,
        List.of(IntentView.create(environmentId, view, claim, workspace)),
        relay.publicKey());
    JsonNode opened = openView(environmentId, view, browserSession, identity, claim);
    return new Workbench(
        view,
        browserSession,
        opened.path("bindingEpoch").asText(),
        opened.path("workspacePath").asText(),
        opened.path("daemonInstanceId").asText(),
        browserConfiguration(
            playwright,
            environmentId,
            browserSession,
            workspace,
            opened,
            view,
            claim,
            relay,
            Map.of("scenario", "shared-documents")));
  }

  private record Workbench(
      UUID viewId,
      UUID browserSessionId,
      String bindingEpoch,
      String workspacePath,
      String daemonInstanceId,
      Map<String, Object> configuration) {}
}
