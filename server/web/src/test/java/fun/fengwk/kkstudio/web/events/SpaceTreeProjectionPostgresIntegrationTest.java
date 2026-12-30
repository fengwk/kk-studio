package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.studio.SpaceDirectory;
import fun.fengwk.kkstudio.studio.SpaceDirectory.CreateFolder;
import fun.fengwk.kkstudio.studio.SpaceDirectory.Rename;
import fun.fengwk.kkstudio.studio.SpaceService;
import fun.fengwk.kkstudio.web.MuxWebSocketTestClient;
import fun.fengwk.kkstudio.web.StudioAccountFilter;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** PostgreSQL-backed directory projection and WebSocket delivery. */
class SpaceTreeProjectionPostgresIntegrationTest extends StudioNodeTestSupport {
  private static final String BASE = "/api/spaces";
  private static final String ORIGIN = "http://localhost";
  private static final String TREE = "space-tree";
  private static final String FENCE = "web_directory_test_fence";
  private static final UUID FIRST = new UUID(0, 1);
  private static final UUID SECOND = new UUID(0, 2);

  @LocalServerPort private int port;
  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper mapper;
  @Autowired private SpaceTreeEventPublisher publisher;
  @Autowired private SpaceService spaces;
  @Autowired private SpaceDirectory directory;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private NotificationBus notifications;

  private MockMvc mvc;
  private Cookie actorCookie;
  private StudioPrincipal actor;

  @BeforeEach
  void setUpActor() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    actorCookie = createAccount("tree-projection-actor");
    actor = accounts.authenticate(actorCookie.getValue()).orElseThrow();
  }

  @Test
  void projectsTheCurrentDirectoryAndDiffsById() throws Exception {
    JsonNode createdSpace =
        requestJson(
            post(BASE)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Tree projection space\"}"));
    Long spaceId = Long.valueOf(createdSpace.get("id").asText());
    String treePath = BASE + "/" + spaceId + "/tree";
    JsonNode httpBaseline = requestJson(get(treePath).cookie(actorCookie));
    var baseline = publisher.project(actor.userId(), spaceId);
    assertEquals(httpBaseline.get("folders").size(), baseline.folders().size());

    JsonNode createdFolder =
        requestJson(
            post(BASE + "/" + spaceId + "/folders")
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"parentId\":null,\"name\":\"Resumed folder\"}"));
    JsonNode currentHttpTree = requestJson(get(treePath).cookie(actorCookie));
    assertFalse(currentHttpTree.has("treeVersion"));
    assertFalse(createdFolder.has("treeVersion"));
    assertTrue(createdSpace.hasNonNull("version"));
    assertEquals(
        createdSpace.path("version").asLong(),
        spaces.requireMember(actor.userId(), spaceId).version());
    var current = publisher.project(actor.userId(), spaceId);
    var delta = SpaceTreeEventPublisher.diff(baseline, current);
    assertEquals(currentHttpTree.get("folders").size(), current.folders().size());
    assertEquals(1, delta.folders().size());
    assertEquals(createdFolder.get("id").asText(), delta.folders().getFirst().id().toString());
    assertTrue(delta.removedFolderIds().isEmpty());
  }

  @Test
  void publishesOnlyCommittedIdDeltasAcrossNodesAndReconnectsWithCurrentSnapshot()
      throws Exception {
    Long ownerId = actor.userId();
    Long space = spaces.create(ownerId, "Shared directory").id();
    Cookie memberCookie = createAccount("peer-member");
    Long memberId = accounts.authenticate(memberCookie.getValue()).orElseThrow().userId();
    spaces.putMember(ownerId, space, memberId);
    Long privateSpace = spaces.create(memberId, "Unrelated directory").id();
    var first = directory.createFolder(ownerId, space, new CreateFolder(null, "A"));
    var second = directory.createFolder(ownerId, space, new CreateFolder(null, "B"));

    try (var peer = startPeer()) {
      int peerPort = peer.getWebServer().getPort();
      var peerDirectory = peer.getBean(SpaceDirectory.class);
      var peerBus = peer.getBean(NotificationBus.class);
      var hints = new LinkedBlockingQueue<String>();
      var fences = new LinkedBlockingQueue<String>();
      var listening = new CountDownLatch(1);
      peerBus.subscribe(SpaceNotifications.CHANNEL, hints::add, () -> {});
      peerBus.subscribe(FENCE, fences::add, listening::countDown);
      assertTrue(listening.await(10, TimeUnit.SECONDS), "peer LISTEN was not ready");

      try (var owner = connect(port, actorCookie);
          var member = connect(peerPort, memberCookie);
          var unrelated = connect(peerPort, memberCookie)) {
        assertNotEquals(connectedNode(owner), connectedNode(member));
        assertEquals("connected", next(unrelated).path("type").asText());
        subscribe(owner, TREE, privateSpace, SECOND);
        assertDenied(next(owner), TREE, privateSpace, SECOND);
        JsonNode initial = snapshot(owner, space, FIRST);
        assertEquals(requestJson(get(BASE + "/" + space + "/tree").cookie(actorCookie)), initial);
        assertEquals(initial, snapshot(member, space, FIRST));
        snapshot(unrelated, privateSpace, FIRST);

        var pendingWrite = new CountDownLatch(1);
        var releaseWrite = new CountDownLatch(1);
        var rollback =
            new FutureTask<Void>(
                () -> {
                  new TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            status.setRollbackOnly();
                            directory.renameFolder(
                                ownerId, space, new Rename(first.id(), "Rolled back", "A"));
                            pendingWrite.countDown();
                            assertTrue(
                                assertDoesNotThrow(() -> releaseWrite.await(25, TimeUnit.SECONDS)));
                          });
                  return null;
                });
        Thread.startVirtualThread(rollback);
        try {
          assertTrue(pendingWrite.await(10, TimeUnit.SECONDS));
          awaitFence(fences);
          assertTrue(hints.isEmpty(), "an open transaction must not publish invalidations");
          // Directory writes lock the space. Another space must still publish across nodes.
          var concurrent =
              directory.createFolder(memberId, privateSpace, new CreateFolder(null, "Concurrent"));
          assertFolderDelta(unrelated, privateSpace, FIRST, concurrent.id(), "Concurrent");
          assertEquals(privateSpace.toString(), hints.poll(10, TimeUnit.SECONDS));
        } finally {
          releaseWrite.countDown();
          rollback.get(10, TimeUnit.SECONDS);
        }
        awaitFence(fences);
        assertTrue(hints.isEmpty(), "rollback must not publish an invalidation");

        peerDirectory.renameFolder(memberId, space, new Rename(second.id(), "Committed", "B"));
        assertFolderDelta(owner, space, FIRST, second.id(), "Committed");
        assertFolderDelta(member, space, FIRST, second.id(), "Committed");
        assertEquals(space.toString(), hints.poll(10, TimeUnit.SECONDS));

        spaces.removeMember(ownerId, space, memberId);
        assertDenied(next(member), TREE, space, FIRST);
        // The access hint must not reset the remaining authorized directories.
        directory.renameFolder(ownerId, space, new Rename(first.id(), "After rollback", "A"));
        assertFolderDelta(owner, space, FIRST, first.id(), "After rollback");
        var privateFolder =
            directory.createFolder(memberId, privateSpace, new CreateFolder(null, "Private"));
        assertFolderDelta(unrelated, privateSpace, FIRST, privateFolder.id(), "Private");
      }

      directory.renameFolder(
          ownerId, space, new Rename(first.id(), "While offline", "After rollback"));
      try (var reconnected = connect(peerPort, actorCookie)) {
        assertEquals("connected", next(reconnected).path("type").asText());
        JsonNode current = snapshot(reconnected, space, SECOND);
        assertEquals("While offline", current.path("folders").get(0).path("name").asText());
        assertEquals("Committed", current.path("folders").get(1).path("name").asText());
      }
    }
  }

  private void awaitFence(LinkedBlockingQueue<String> fences) throws InterruptedException {
    notifications.publish(FENCE, "ready");
    assertEquals("ready", fences.poll(10, TimeUnit.SECONDS));
  }

  private Cookie createAccount(String username) {
    accounts.create(username, "password-123", StudioRole.USER);
    return new Cookie(
        StudioBrowserSession.COOKIE, accounts.login(username, "password-123").token());
  }

  private static MuxWebSocketTestClient connect(int port, Cookie cookie) throws Exception {
    return MuxWebSocketTestClient.connect(
        HttpClient.newHttpClient(),
        URI.create("ws://localhost:" + port + ClientWebSocketHandler.PATH),
        cookie.getName() + "=" + cookie.getValue(),
        ORIGIN + ":" + port);
  }

  private JsonNode next(MuxWebSocketTestClient socket) throws Exception {
    JsonNode frame;
    do {
      frame = mapper.readTree(socket.nextText());
    } while ("heartbeat".equals(frame.path("type").asText()));
    return frame;
  }

  private UUID connectedNode(MuxWebSocketTestClient socket) throws Exception {
    JsonNode frame = next(socket);
    assertEquals("connected", frame.path("type").asText());
    return UUID.fromString(frame.path("eventNodeId").asText());
  }

  private void subscribe(MuxWebSocketTestClient socket, String kind, Long space, UUID id)
      throws Exception {
    var frame = mapper.createObjectNode().put("type", "subscribe");
    frame.putObject("resource").put("kind", kind).put("id", space.toString());
    if (id != null) {
      frame.put("subscriptionId", id.toString());
    }
    socket.sendText(frame.toString());
  }

  private JsonNode snapshot(MuxWebSocketTestClient socket, Long space, UUID id) throws Exception {
    subscribe(socket, TREE, space, id);
    assertFrame(next(socket), "subscribed", TREE, space, id);
    return assertDirectoryEvent(next(socket), "snapshot", space, id);
  }

  private static void assertFrame(JsonNode frame, String type, String kind, Long space, UUID id) {
    assertEquals(type, frame.path("type").asText(), frame::toString);
    assertEquals(kind, frame.path("resource").path("kind").asText());
    assertEquals(space.toString(), frame.path("resource").path("id").stringValue());
    if (id != null) {
      assertEquals(id.toString(), frame.path("subscriptionId").asText());
      assertFalse(frame.has("cursor"));
      assertFalse(frame.has("version"));
    }
  }

  private static JsonNode assertDirectoryEvent(JsonNode frame, String name, Long space, UUID id) {
    assertFrame(frame, "event", TREE, space, id);
    assertEquals(name, frame.path("name").asText());
    JsonNode data = frame.path("data");
    assertFalse(data.has("treeVersion"));
    assertFalse(data.has("fromCursor"));
    return data;
  }

  private void assertFolderDelta(
      MuxWebSocketTestClient socket, Long space, UUID id, Long folder, String name)
      throws Exception {
    JsonNode delta = assertDirectoryEvent(next(socket), "delta", space, id);
    assertEquals(1, delta.path("folders").size());
    assertEquals(folder.toString(), delta.path("folders").get(0).path("id").stringValue());
    assertEquals(name, delta.path("folders").get(0).path("name").asText());
    assertTrue(delta.path("sessions").isEmpty());
    assertTrue(delta.path("removedFolderIds").isEmpty());
    assertTrue(delta.path("removedSessionIds").isEmpty());
  }

  private static void assertDenied(JsonNode frame, String kind, Long space, UUID id) {
    assertFrame(frame, "error", kind, space, id);
    assertEquals("RESOURCE_NOT_FOUND", frame.path("code").asText());
    assertFalse(frame.has("data"));
  }

  private JsonNode requestJson(MockHttpServletRequestBuilder request) throws Exception {
    String body =
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return mapper.readTree(body);
  }
}
