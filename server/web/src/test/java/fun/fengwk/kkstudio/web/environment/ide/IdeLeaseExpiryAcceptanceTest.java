package fun.fengwk.kkstudio.web.environment.ide;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import okhttp3.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.daemon.IdeCall;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandCaller;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.dto.IdeRecoveryRequestDTO;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore.Snapshot;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.web.events.ClientWebSocketHandler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@EnabledIfSystemProperty(
    named = IdeProductionChainSupport.CODE_SERVER_RELEASE_PROPERTY,
    matches = ".*")
class IdeLeaseExpiryAcceptanceTest extends IdeProductionChainSupport {

  @Autowired private IdeCommandTransport transport;

  /** 租约到期后，当前用户可通过环境 API 读取草稿，但不能复用旧视图和 Cookie。 */
  @Test
  @EnabledIfSystemProperty(named = "kk-studio.it.ide.lease-expiry", matches = "true")
  void preservesDirtyTextForRecoveryWhenLeaseReclaimsView() throws Exception {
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
      var owner = transport.connectionIdentity(EnvironmentId.parse(environmentId)).orElseThrow();
      assertTrue(owner.daemonInstanceId().equals(daemonInstance), "opening daemon changed");
      var initial = currentSnapshot(environmentId);
      assertEquals(firstEpoch, initial.find(viewId).orElseThrow().bindingEpoch());
      var original = new OpenedView(owner, viewId, initial.revision());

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
      Path backupPath = daemon.ideRecoveryBackup(viewId);
      awaitLeaseRelease(original, backupPath);
      JsonNode backup = JsonMapper.builder().build().readTree(Files.readString(backupPath));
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
      String recovery = "/api/ide/environments/" + environmentId + "/recovery";
      var mapper = JsonMapper.builder().build();
      var list = new IdeRecoveryRequestDTO("", "", "", 0, 0, false);
      var entries = postJson(recovery, mapper.writeValueAsString(list), 200).path("entries");
      assertEquals(1, entries.size());
      var entry = entries.get(0);
      assertTrue(entry.path("complete").asBoolean());
      assertEquals(1, entry.path("documents").asInt());
      String key = entry.path("key").asText();
      String version = entry.path("version").asText();
      var read = new IdeRecoveryRequestDTO("", key, version, 0, 0, false);
      var draft = postJson(recovery, mapper.writeValueAsString(read), 200);
      assertEquals(document.path("path"), draft.path("path"));
      assertFalse(draft.path("more").asBoolean());
      assertEquals(
          document.path("text").asText(),
          new String(
              Base64.getDecoder().decode(draft.path("content").asText()), StandardCharsets.UTF_8));
      var delete = new IdeRecoveryRequestDTO("", key, version, 0, 0, true);
      postJson(recovery, mapper.writeValueAsString(delete), 200);
      assertFalse(Files.exists(backupPath));
      assertEquals(initialText, Files.readString(workspace.resolve("editable.txt")));
      browserDriver.proceed();
      browserDriver.await("done");
      browserDriver.finish();
    }
  }

  private void awaitLeaseRelease(OpenedView original, Path backupPath) {
    var caller = new IdeCommandCaller(transport, IdeViewService.DEFAULT_COMMAND_TIMEOUT);
    var list = IdeCommand.newBuilder().setAction(IdeAction.LIST_VIEWS).build();
    var environment = original.owner().environmentId();
    // 网关按 Owner 的周期快照判定；测试直查 LIST_VIEWS 不会刷新它。
    // 等 Owner 不再记录 OPEN，再独立确认同代 Daemon 已删除视图；CLOSING 本身不是释放证明。
    await("lease reclaimed the original view")
        .atMost(Duration.ofMinutes(11))
        .pollDelay(Duration.ZERO)
        .pollInterval(Duration.ofMillis(200))
        .until(
            () -> {
              assertTrue(daemon.alive(), "daemon exited before lease reclamation");
              if (!Files.isRegularFile(backupPath)
                  || !original.ownerObservedClose(currentSnapshot(environment.toString()))) {
                return false;
              }
              IdeCall call = caller.callConfirmed(environment, list);
              return original.releasedBy(
                  call, transport.connectionIdentity(environment).orElseThrow());
            });
  }

  record OpenedView(DaemonConnectionIdentity owner, UUID viewId, long revision) {
    boolean ownerObservedClose(Snapshot cached) {
      return cached.revision() > revision
          && cached.find(viewId).filter(view -> view.state() == IdeViewState.OPEN).isEmpty();
    }

    boolean releasedBy(IdeCall call, DaemonConnectionIdentity current) {
      assertTrue(
          owner.equals(call.identity()) && owner.equals(current), "daemon generation changed");
      var reply = call.reply();
      assertTrue(reply.getOk(), "LIST_VIEWS failed");
      assertFalse(reply.hasViewId(), "expected a list, not a view acknowledgement");
      assertTrue(
          reply.hasRevision() && reply.getRevision() > revision, "expected a newer snapshot");
      return reply.getViewsList().stream()
          .noneMatch(view -> viewId.toString().equals(view.getViewId()));
    }
  }
}
