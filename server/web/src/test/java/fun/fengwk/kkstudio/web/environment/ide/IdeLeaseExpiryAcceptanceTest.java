package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import okhttp3.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@EnabledIfSystemProperty(
    named = IdeProductionChainSupport.CODE_SERVER_RELEASE_PROPERTY,
    matches = ".*")
class IdeLeaseExpiryAcceptanceTest extends IdeProductionChainSupport {

  /** 真正到期后，编辑器草稿应有本机备份，旧视图和 Cookie 均不可复用。 */
  @Test
  @EnabledIfSystemProperty(named = "kk-studio.it.ide.lease-expiry", matches = "true")
  void preservesDirtyTextForLocalRecoveryWhenLeaseReclaimsView() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();

    browserTempDir = Files.createTempDirectory("kk-ide-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    Path workspace = daemon.workspaceDirectory();
    String initialText = "initial text in workspace";
    Files.writeString(workspace.resolve("editable.txt"), initialText, StandardCharsets.UTF_8);
    Files.createDirectory(workspace.resolve(".vscode"));
    Files.writeString(
        workspace.resolve(".vscode/settings.json"),
        "{\"files.autoSave\":\"off\"}\n",
        StandardCharsets.UTF_8);

    UUID browserSessionId = UUID.randomUUID();
    BrowserRelayIdentity relayIdentity = newBrowserRelayIdentity();
    try (EventChannel oldEvents = connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
      EventIdentity oldIdentity = oldEvents.awaitConnected();
      UUID viewId = UUID.randomUUID();
      UUID firstClaim = UUID.randomUUID();
      oldEvents.registerUsage(
          browserSessionId,
          1L,
          List.of(
              IntentView.create(environmentId, viewId, firstClaim, daemon.workspaceDirectory())),
          relayIdentity.publicKey());
      JsonNode opened = openView(environmentId, viewId, browserSessionId, oldIdentity, firstClaim);
      long firstEpoch = Long.parseLong(opened.path("bindingEpoch").asText());
      String daemonInstance = opened.path("daemonInstanceId").asText();

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(
          browserConfiguration(
              playwright,
              environmentId,
              browserSessionId,
              workspace,
              opened,
              viewId,
              firstClaim,
              relayIdentity,
              Map.of("scenario", "lease-expiry-dirty")));

      browserDriver.await("workbench-ready");
      browserDriver.await("editor-ready");
      browserDriver.proceed();
      JsonNode dirty = browserDriver.await("dirty-ready");
      String oldCookie = dirty.path("cookie").asText();
      assertFalse(oldCookie.isBlank(), "the dirty browser session must expose its real cookie");
      assertEquals(
          initialText,
          Files.readString(workspace.resolve("editable.txt"), StandardCharsets.UTF_8),
          "the browser must not save the dirty editor before refresh");

      // Simulate loss of the document's usage proof, but keep the actual workbench connected
      // until expiry so its extension host can provide a complete snapshot before it is stopped.
      oldEvents.registerUsage(browserSessionId, 2L, List.of(), relayIdentity.publicKey());
      awaitViewReleased(environmentId, viewId, Duration.ofMinutes(11));
      JsonNode backup =
          JsonMapper.builder().build().readTree(Files.readString(daemon.ideRecoveryBackup(viewId)));
      assertTrue(backup.path("complete").asBoolean());
      assertEquals(Long.toString(firstEpoch), backup.path("bindingEpoch").asText());
      assertEquals(1, backup.path("documents").size());
      JsonNode document = backup.path("documents").get(0);
      assertEquals(workspace.resolve("editable.txt").toString(), document.path("path").asText());
      assertEquals(initialText + " lease-expiry-dirty", document.path("text").asText());
      assertEquals(initialText, Files.readString(workspace.resolve("editable.txt")));
      assertViewRejected(environmentId, viewId, oldCookie, "an expired cookie must not authorize");

      try (EventChannel newEvents =
          connectEventChannel(webSocketUrl(ClientWebSocketHandler.PATH))) {
        EventIdentity newIdentity = newEvents.awaitConnected();
        UUID newClaim = UUID.randomUUID();
        newEvents.registerUsage(
            browserSessionId,
            1L,
            List.of(IntentView.resume(environmentId, viewId, newClaim, daemonInstance, firstEpoch)),
            relayIdentity.publicKey());
        try (Response response =
            postOpenView(
                environmentId, viewId, browserSessionId, newIdentity, newClaim, "resume")) {
          assertEquals(409, response.code());
          JsonNode problem = JsonMapper.builder().build().readTree(response.body().string());
          assertEquals("VIEW_GONE", problem.path("reason").asText());
        }
      }
      browserDriver.proceed();
      browserDriver.await("done");
      browserDriver.finish();
    }
  }
}
