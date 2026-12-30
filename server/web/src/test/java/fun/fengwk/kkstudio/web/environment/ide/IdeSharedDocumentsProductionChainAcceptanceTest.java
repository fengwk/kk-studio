package fun.fengwk.kkstudio.web.environment.ide;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayOrigins;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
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
class IdeSharedDocumentsProductionChainAcceptanceTest extends IdeWorkbenchCluster {

  @Autowired private IdeGatewayOrigins origins;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService spaces;
  @Autowired private ChatSpaceShares shares;
  @Autowired private SpaceAccess spaceAccess;
  @Autowired private JdbcTemplate jdbc;

  @Test
  void sharesSavesAndRecoversDirtyTextAcrossDaemonRestart() throws Exception {
    Path playwright = explicitPlaywrightModule();
    Path node = nodeBinary();
    assertPackagedDiffAssetServed();
    browserTempDir = Files.createTempDirectory("kk-ide-shared-br-");
    Files.setPosixFilePermissions(browserTempDir, PosixFilePermissions.fromString("rwx------"));

    String environmentId = startEnvironmentAndDaemon();
    assertOwnedByFirstNode(environmentId);
    Path workspace = daemon.workspaceDirectory();
    Path file = workspace.resolve("shared-draft.txt");
    Path state = daemon.ideDocumentStoreState();
    byte[] original = "\ufeffbase\nlast\n".getBytes(StandardCharsets.UTF_8);
    byte[] firstSave = "\ufeffAbase\nlastC\n".getBytes(StandardCharsets.UTF_8);
    Files.write(file, original);
    daemon.writeUserSettings(
        """
        {"files.autoSave":"off","workbench.startupEditor":"none"}
        """);

    Long ownerId = WebAccountTestFixture.adminUserId(jdbc);
    String username = "shared-workbench-" + UUID.randomUUID().toString().substring(0, 8);
    String password = UUID.randomUUID().toString();
    var member = accounts.create(username, password, StudioRole.USER);
    assertNotEquals(ownerId, member.id());
    Long spaceId = spaces.create(ownerId, "Shared Workbench acceptance").id();
    spaces.putMember(ownerId, spaceId, member.id(), Role.MEMBER);
    Long environment = Long.valueOf(environmentId);
    assertFalse(spaceAccess.canUseEnv(member.id(), environment, spaceId));
    shares.share(ownerId, spaceId, AssetKind.ENVIRONMENT, environment);
    assertTrue(spaceAccess.canUseEnv(member.id(), environment, spaceId));
    assertFalse(spaceAccess.canUseEnv(member.id(), environment, null));
    // B authenticates the member and holds their open intent. Both PUTs and the browser's
    // IDE data bridges still use A, which must claim the member's intent from B over TLS.
    String memberOrigin = "http://localhost:" + peer.getWebServer().getPort();
    String memberEvents =
        "ws://localhost:" + peer.getWebServer().getPort() + ClientWebSocketHandler.PATH;
    String memberCookie =
        StudioBrowserSession.COOKIE
            + "="
            + peer.getBean(StudioAccountService.class).login(username, password).token();

    String eventUrl = webSocketUrl(ClientWebSocketHandler.PATH);
    Workbench first;
    Workbench second;
    byte[] retainedState;
    try (HttpClient memberHttp = HttpClient.newHttpClient();
        EventChannel firstEvents = connectEventChannel(eventUrl);
        EventChannel secondEvents =
            EventChannel.connect(memberHttp, memberEvents, memberCookie, memberOrigin)) {
      first = openWorkbench(firstEvents, ownerNodeId, environmentId, workspace, playwright, null);
      second =
          openWorkbench(
              secondEvents,
              peerNodeId(),
              environmentId,
              workspace,
              playwright,
              new ScopedMember(memberHttp, memberCookie, spaceId));
      assertEquals(first.daemonInstanceId(), second.daemonInstanceId());
      assertFalse(first.workspacePath().isBlank(), "first managed workspace is required");
      assertFalse(second.workspacePath().isBlank(), "second managed workspace is required");
      assertNotEquals(
          first.workspacePath(), second.workspacePath(), "workspace files are view-local");
      assertEquals(1, daemon.codeServerProcesses().size(), "both views share one managed server");

      browserDriver = BrowserDriver.start(node, recordsDir());
      browserDriver.send(first.configuration());
      browserDriver.send(second.configuration());
      browserDriver.await("shared-editors-ready");
      assertEquals(
          spaceId,
          currentSnapshot(environmentId).find(second.viewId()).orElseThrow().chatSpaceId(),
          "the member's live view must be bound to the shared space");
      // Opening and editing must use the Daemon's document store, not native VS Code backup.
      byte[] cleanState = Files.readAllBytes(state);
      browserDriver.proceed();
      browserDriver.await("shared-draft-dirty");
      assertArrayEquals(original, Files.readAllBytes(file), "shared Dirty must not write to disk");
      assertFalse(
          Arrays.equals(cleanState, Files.readAllBytes(state)),
          "the Go Daemon must persist the shared edit before it becomes visible to the peer");

      browserDriver.proceed();
      browserDriver.await("shared-local-history-verified");
      assertArrayEquals(original, Files.readAllBytes(file), "undo and redo must not write to disk");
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
    assertOwnedByFirstNode(environmentId);
    assertEquals(0, daemon.codeServerProcesses().size(), "recovery must start without code-server");
    assertArrayEquals(retainedState, Files.readAllBytes(state), "restart must use the same store");
    try (EventChannel recoveredEvents = connectEventChannel(eventUrl)) {
      Workbench recovered =
          openWorkbench(recoveredEvents, ownerNodeId, environmentId, workspace, playwright, null);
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
          "\ufeffBAbase\nlastC\n".getBytes(StandardCharsets.UTF_8),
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
      EventChannel events,
      UUID expectedEventNode,
      String environmentId,
      Path workspace,
      Path playwright,
      ScopedMember member)
      throws Exception {
    EventIdentity identity = events.awaitConnected();
    assertEquals(expectedEventNode.toString(), identity.eventNodeId());
    UUID browserSession = UUID.randomUUID();
    UUID view = UUID.randomUUID();
    UUID claim = UUID.randomUUID();
    BrowserRelayIdentity relay = newBrowserRelayIdentity();
    events.registerUsage(
        browserSession,
        1L,
        List.of(IntentView.create(environmentId, view, claim, workspace)),
        relay.publicKey());
    JsonNode opened =
        member == null
            ? openView(environmentId, view, browserSession, identity, claim)
            : openScopedView(environmentId, view, browserSession, identity, claim, member);
    var binding = currentSnapshot(environmentId).find(view).orElseThrow();
    assertEquals(expectedEventNode, binding.eventNodeId());
    assertEquals(identity.connectionId(), binding.connectionId().toString());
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
            Map.of(
                "scenario",
                "shared-documents",
                "accountCookie",
                member == null ? adminCookieHeader() : member.cookie())));
  }

  private JsonNode openScopedView(
      String environmentId,
      UUID view,
      UUID browserSession,
      EventIdentity identity,
      UUID claim,
      ScopedMember member)
      throws Exception {
    var mapper = JsonMapper.builder().build();
    var body =
        (ObjectNode)
            mapper.readTree(openViewBody(view, browserSession, identity, claim, "create", null));
    body.put("chatSpaceId", member.spaceId().toString());
    var request =
        HttpRequest.newBuilder(
                URI.create(baseUrl() + "/api/ide/environments/" + environmentId + "/views/" + view))
            .header("Origin", baseUrl())
            .header("Content-Type", "application/json")
            .header("Cookie", member.cookie())
            .PUT(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build();
    var response = member.http().send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), "the member must open using their scoped grant");
    JsonNode opened = mapper.readTree(response.body());
    daemon.recordView(view, opened.path("daemonInstanceId").asText());
    return opened;
  }

  private record ScopedMember(HttpClient http, String cookie, Long spaceId) {}

  private record Workbench(
      UUID viewId,
      UUID browserSessionId,
      String bindingEpoch,
      String workspacePath,
      String daemonInstanceId,
      Map<String, Object> configuration) {}
}
