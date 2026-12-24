package fun.fengwk.kkstudio.web;

import static java.util.stream.Collectors.toUnmodifiableSet;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.SessionCwdProbe;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** HTTP attachment-ownership contracts backed by PostgreSQL Testcontainers and in-memory S3. */
@Import(WebStorageS3TestConfiguration.class)
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
class AttachmentOwnershipHttpIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final String CWD = "/workspace";
  private static final byte[] CONTENT = "real attachment bytes".getBytes(StandardCharsets.UTF_8);

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private InMemoryS3StorageService s3;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceShares chatSpaceShares;

  @MockitoBean private SessionCwdProbe sessionCwdProbe;
  @MockitoBean private SkillRelay skills;
  @MockitoBean private EnvironmentHostQueries hostQueries;

  private MockMvc mvc;
  private Cookie administrator;
  private Cookie alice;
  private Cookie bob;
  private UUID agentId;

  @BeforeEach
  void setUp() throws Exception {
    s3.clear();
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    administrator =
        login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    createUser("attach-owner-a");
    createUser("attach-owner-b");
    alice = login("attach-owner-a", "password-123");
    bob = login("attach-owner-b", "password-123");
    UUID administratorId = WebAccountTestFixture.adminUserId(jdbc);
    agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            administratorId);
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, 'attachment-test', '{}'::jsonb)",
        ENVIRONMENT_ID,
        administratorId);
    when(sessionCwdProbe.probe(EnvironmentId.of(ENVIRONMENT_ID), CWD))
        .thenReturn(new HostStamp(EnvironmentId.of(ENVIRONMENT_ID), UUID.randomUUID()));
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation -> Optional.of(new HostStamp(invocation.getArgument(0), UUID.randomUUID())));
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
  }

  @Test
  void usersCannotCompleteDeleteOrReferenceAnotherUsersUploadAndOwnerCanStillConsumeIt()
      throws Exception {
    mvc.perform(get("/api/platform/settings").cookie(alice).header("Origin", ORIGIN))
        .andExpect(status().isForbidden());
    Upload source = upload(alice, "shared-source.txt");

    // Upload endpoints are user-owned: neither another normal user nor an administrator can
    // complete or delete this upload; each refusal leaves the pending row available to Alice.
    postJson(uploadPath(source.id()) + "/complete", bob, "").andExpect(status().isNotFound());
    deleteWithOrigin(uploadPath(source.id()), bob).andExpect(status().isNotFound());
    postJson(uploadPath(source.id()) + "/complete", administrator, "")
        .andExpect(status().isNotFound());
    deleteWithOrigin(uploadPath(source.id()), administrator).andExpect(status().isNotFound());
    assertEquals(
        1, count("select count(*) from storage_upload where id = ?", UUID.fromString(source.id())));

    source = complete(alice, source);
    String blobId = source.blobId();
    String aliceSpace = createSpace("Alice", "attach-owner-a");
    String bobSpace = createSpace("Bob", "attach-owner-b");
    String bobSession = createdSessionId(bob, bobSpace, "Bob's own session");

    // Cross-user Session attachment is rejected before a session/reference edge is created.
    long refCountBeforeMessageAttempt = blobRefCount(blobId);
    String badBobMessage = attachmentMessage(source.id());
    createSession(bob, bobSpace, badBobMessage).andExpect(status().isBadRequest());
    assertEquals(refCountBeforeMessageAttempt, blobRefCount(blobId));
    assertEquals(
        0,
        count(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            UUID.fromString(bobSession),
            UUID.fromString(blobId)));

    // The same upload remains consumable by its owner after the rejected cross-user attempt.
    String aliceSession = createdSessionId(alice, aliceSpace, attachmentMessage(source.id()));
    assertEquals(
        1,
        count(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            UUID.fromString(aliceSession),
            UUID.fromString(blobId)));
    // Text blobs have no generated preview object. Presigning is authorization against an ACTIVE
    // blob (StorageBlobManager.presignPreviewUrl); seed the object so the in-memory fixture also
    // models a usable preview URL target.
    s3.putDirect(StorageObjectKeys.blobPreview(UUID.fromString(blobId)), CONTENT, "image/webp");
    signSession(alice, aliceSession, blobId, "download-url").andExpect(status().isOk());
    signSession(alice, aliceSession, blobId, "preview-url").andExpect(status().isOk());

    signSession(bob, aliceSession, blobId, "download-url").andExpect(status().isNotFound());
    signSession(bob, aliceSession, blobId, "preview-url").andExpect(status().isNotFound());
    signSession(bob, bobSession, blobId, "download-url").andExpect(status().isNotFound());
    signSession(bob, bobSession, blobId, "preview-url").andExpect(status().isNotFound());
    getResource(bob, aliceSession, blobId).andExpect(status().isNotFound());
    getResource(alice, aliceSession, blobId).andExpect(status().isOk());
    getResource(bob, bobSession, blobId).andExpect(status().isNotFound());

    // Membership grants access to a held attachment, not to the same Blob under an unrelated
    // Session.
    UUID bobId = userId("attach-owner-b");
    addMember(aliceSpace, bobId);
    signSession(bob, aliceSession, blobId, "download-url").andExpect(status().isOk());
    MvcResult stream =
        getResource(bob, aliceSession, blobId).andExpect(request().asyncStarted()).andReturn();
    mvc.perform(asyncDispatch(stream))
        .andExpect(status().isOk())
        .andExpect(content().bytes(CONTENT));
    getResource(bob, bobSession, blobId).andExpect(status().isNotFound());
    deleteWithOrigin("/api/chat-spaces/" + aliceSpace + "/members/" + bobId, administrator)
        .andExpect(status().isOk());
    signSession(bob, aliceSession, blobId, "download-url").andExpect(status().isNotFound());
    getResource(bob, aliceSession, blobId).andExpect(status().isNotFound());

    assertCanvasOwnership(alice, bob, aliceSpace, bobSpace);

    Upload disposable = complete(alice, upload(alice, "delete-me.txt"));
    deleteWithOrigin(uploadPath(disposable.id()), alice).andExpect(status().isNoContent());
  }

  @Test
  void omittedImagesAreConsumedWithoutGrantingSessionAccess() throws Exception {
    String space = createSpace("Alice", "attach-owner-a");
    addMember(space, userId("attach-owner-b"));
    byte[] first = png(8);
    byte[] last = png(9);
    Upload kept = uploadImage(first);
    Upload omitted = uploadImage(last);
    // Keep the omitted blob live independently so a 404 proves missing authorization.
    reuseImage(last, omitted);
    var contents = new ArrayList<Map<String, String>>();
    contents.add(Map.of("type", "ATTACHMENT", "uploadId", kept.id()));
    // Fill the default 20 slots and omit one more upload of the already held blob.
    for (int i = 0; i < 20; i++) {
      contents.add(Map.of("type", "ATTACHMENT", "uploadId", reuseImage(first, kept)));
    }
    contents.add(Map.of("type", "ATTACHMENT", "uploadId", omitted.id()));
    // A repeated omitted upload still fails acceptance and rolls back all earlier consumption.
    contents.add(contents.getLast());
    createSession(alice, space, mapper.writeValueAsString(contents))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("STORAGE_VERIFICATION"));
    contents.removeLast();
    String session = createdSessionId(alice, space, mapper.writeValueAsString(contents));

    assertEquals(
        0,
        count(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            UUID.fromString(session),
            UUID.fromString(omitted.blobId())));
    assertEquals(1, blobRefCount(omitted.blobId()));
    assertEquals(1, blobRefCount(kept.blobId()));
    assertEquals(
        1, count("select count(*) from storage_upload where cleanup_requested_at is null"));
    signSession(bob, session, kept.blobId(), "download-url").andExpect(status().isOk());
    signSession(bob, session, omitted.blobId(), "download-url").andExpect(status().isNotFound());
    signSession(bob, session, omitted.blobId(), "preview-url").andExpect(status().isNotFound());
    getResource(bob, session, omitted.blobId()).andExpect(status().isNotFound());
  }

  private static byte[] png(int color) throws Exception {
    var output = new ByteArrayOutputStream();
    var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
    image.setRGB(0, 0, color);
    assertTrue(ImageIO.write(image, "png", output));
    return output.toByteArray();
  }

  private Upload uploadImage(byte[] bytes) throws Exception {
    String id = pendingId(reserve(alice, "photo.png", null, "image/png", bytes));
    s3.putDirect(StorageObjectKeys.uploadOriginal(UUID.fromString(id)), bytes, "image/png");
    return complete(alice, new Upload(id, null));
  }

  private String reuseImage(byte[] bytes, Upload source) throws Exception {
    JsonNode copy = reserve(alice, "copy.png", source.id(), "image/png", bytes);
    assertEquals("READY", copy.get("type").asText());
    assertEquals(source.blobId(), copy.get("blobId").asText());
    return copy.get("id").asText();
  }

  @Test
  void dedupRequiresAnOwnedReadyUploadProofOrVerifiedBytes() throws Exception {
    Upload source = complete(alice, upload(alice, "source.txt"));
    String blobId = source.blobId();
    JsonNode reuse = reserve(alice, "alice-copy.txt", source.id());
    assertEquals("READY", reuse.path("type").asText());
    assertEquals(blobId, reuse.path("blobId").asText());
    assertNotEquals(source.id(), reuse.path("id").asText());
    assertEquals(2, blobRefCount(blobId));

    // Digest/length alone, a Blob ID, and Alice's actual upload ID all fail to prove Bob's holding.
    String bobPending = pendingId(reserve(bob, "same-bytes.txt", null));
    pendingId(reserve(bob, "bare-blob-id.txt", blobId));
    String wrongPending = pendingId(reserve(bob, "foreign-proof.txt", source.id()));
    byte[] wrongBytes = CONTENT.clone();
    wrongBytes[0] ^= 1;
    putBytes(wrongPending, wrongBytes);
    postJson(uploadPath(wrongPending) + "/complete", bob, "")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("STORAGE_VERIFICATION"));
    assertEquals(2, blobRefCount(blobId));

    String aliceSpace = createSpace("Alice", "attach-owner-a");
    String aliceSession = createdSessionId(alice, aliceSpace, attachmentMessage(source.id()));
    // Alice's consumed upload no longer proves a current holding even though the Blob remains live.
    pendingId(reserve(alice, "consumed-proof.txt", source.id()));
    signSession(bob, aliceSession, blobId, "download-url").andExpect(status().isNotFound());

    // Bob gets an independent, consumable upload only after submitting the matching bytes.
    putBytes(bobPending, CONTENT);
    Upload bobUpload = complete(bob, new Upload(bobPending, null));
    assertEquals(blobId, bobUpload.blobId());
    assertEquals(1, count("select count(*) from storage_blob"));
    String originalKey = StorageObjectKeys.blobOriginal(UUID.fromString(blobId));
    assertEquals(
        Set.of(originalKey),
        s3.keys().stream().filter(key -> key.startsWith("blobs/")).collect(toUnmodifiableSet()));
    assertEquals(3, blobRefCount(blobId));

    String bobSpace = createSpace("Bob", "attach-owner-b");
    String bobSession = createdSessionId(bob, bobSpace, attachmentMessage(bobUpload.id()));
    assertEquals(3, blobRefCount(blobId));
    signSession(bob, bobSession, blobId, "download-url").andExpect(status().isOk());
    signSession(bob, aliceSession, blobId, "download-url").andExpect(status().isNotFound());
  }

  private void assertCanvasOwnership(
      Cookie owner, Cookie other, String ownerSpace, String otherSpace) throws Exception {
    String canvasId = createCanvas(owner, ownerSpace, "Owner canvas");
    String otherCanvas = createCanvas(other, otherSpace, "Other canvas");
    Upload source = complete(owner, upload(owner, "canvas-source.txt"));
    String blobId = source.blobId();

    // The other user's Canvas cannot consume Alice's READY upload; no resource edge is retained.
    long refCountBefore = blobRefCount(blobId);
    postJson(canvasCommandPath(otherCanvas), other, createBlobNodeCommand(source.id()))
        .andExpect(status().isNotFound());
    assertEquals(
        0,
        count(
            "select count(*) from canvas_resource where canvas_id = ?",
            UUID.fromString(otherCanvas)));
    assertEquals(refCountBefore, blobRefCount(blobId));

    // Alice's same upload still succeeds after Bob's rejected reference attempt.
    JsonNode accepted =
        json(
            postJson(canvasCommandPath(canvasId), owner, createBlobNodeCommand(source.id()))
                .andExpect(status().isOk())
                .andReturn());
    String resourceBlobId = accepted.at("/nodes/0/node/resources/0/blobId").asText();
    assertEquals(blobId, resourceBlobId);
    assertEquals(
        1,
        count(
            "select count(*) from canvas_resource where canvas_id = ? and blob_id = ?",
            UUID.fromString(canvasId),
            UUID.fromString(blobId)));

    // Canvas signing is keyed by Canvas + Blob ID, not the Resource row ID.
    String path = "/api/canvas/canvases/" + canvasId + "/blobs/" + blobId;
    postJson(path + "/download-url", owner, "").andExpect(status().isOk());
    postJson(path + "/preview-url", owner, "").andExpect(status().isOk());
    postJson(path + "/download-url", other, "").andExpect(status().isNotFound());
    postJson(path + "/preview-url", other, "").andExpect(status().isNotFound());
    String otherCanvasBlobPath = "/api/canvas/canvases/" + otherCanvas + "/blobs/" + blobId;
    postJson(otherCanvasBlobPath + "/download-url", other, "").andExpect(status().isNotFound());
    postJson(otherCanvasBlobPath + "/preview-url", other, "").andExpect(status().isNotFound());
    // Also reject a blob not held by Alice's Canvas, even though Alice owns the Canvas.
    postJson(
            "/api/canvas/canvases/" + canvasId + "/blobs/" + UUID.randomUUID() + "/download-url",
            owner,
            "")
        .andExpect(status().isNotFound());
  }

  private JsonNode reserve(Cookie user, String filename, String reuseUploadId) throws Exception {
    return reserve(user, filename, reuseUploadId, "text/plain", CONTENT);
  }

  private JsonNode reserve(
      Cookie user, String filename, String reuseUploadId, String mediaType, byte[] bytes)
      throws Exception {
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    Map<String, Object> request =
        new HashMap<>(
            Map.of(
                "filename",
                filename,
                "mediaType",
                mediaType,
                "sizeBytes",
                Integer.toString(bytes.length),
                "sha256",
                sha));
    if (mediaType.equals("image/png")) {
      request.put("originalWidth", 8);
      request.put("originalHeight", 8);
      request.put("storedWidth", 8);
      request.put("storedHeight", 8);
    }
    if (reuseUploadId != null) {
      request.put("reuseUploadId", reuseUploadId);
    }
    return json(
        postJson("/api/platform/storage/uploads", user, mapper.writeValueAsString(request))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private static String pendingId(JsonNode reservation) {
    assertEquals("PENDING", reservation.path("type").asText());
    assertTrue(reservation.path("presignedPut").isObject());
    assertFalse(reservation.has("blobId"));
    return reservation.get("id").asText();
  }

  private void putBytes(String id, byte[] bytes) {
    s3.putDirect(StorageObjectKeys.uploadOriginal(UUID.fromString(id)), bytes, "text/plain");
  }

  private Upload upload(Cookie user, String filename) throws Exception {
    String id = pendingId(reserve(user, filename, null));
    putBytes(id, CONTENT);
    return new Upload(id, null);
  }

  private Upload complete(Cookie user, Upload pending) throws Exception {
    JsonNode ready =
        json(
            postJson(uploadPath(pending.id()) + "/complete", user, "")
                .andExpect(status().isOk())
                .andReturn());
    assertEquals("READY", ready.get("type").asText());
    assertNotEquals(pending.id(), ready.get("blobId").asText());
    return new Upload(pending.id(), ready.get("blobId").asText());
  }

  private String createSpace(String title, String username) {
    UUID administratorId = WebAccountTestFixture.adminUserId(jdbc);
    var space = chatSpaces.create(administratorId, title + " chat");
    chatSpaces.putMember(administratorId, space.id(), userId(username), Role.OWNER);
    chatSpaceShares.share(administratorId, space.id(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    chatSpaceShares.share(administratorId, space.id(), AssetKind.AGENT, agentId);
    return space.id().toString();
  }

  private UUID userId(String username) {
    return jdbc.queryForObject(
        "select id from studio_user where username = ?", UUID.class, username);
  }

  private void addMember(String spaceId, UUID userId) {
    chatSpaces.putMember(
        WebAccountTestFixture.adminUserId(jdbc), UUID.fromString(spaceId), userId, Role.MEMBER);
  }

  private ResultActions createSession(Cookie owner, String spaceId, String message)
      throws Exception {
    String contents = message.startsWith("[") ? message : textMessage(message);
    String body =
        mapper.writeValueAsString(
            Map.of(
                "title", "Attachment session",
                "environmentId", ENVIRONMENT_ID,
                "cwd", CWD,
                "agentId", agentId,
                "contents", mapper.readTree(contents)));
    return postJson("/api/chat-spaces/" + spaceId + "/sessions", owner, body);
  }

  private String createdSessionId(Cookie owner, String spaceId, String contents) throws Exception {
    return json(createSession(owner, spaceId, contents).andExpect(status().isOk()).andReturn())
        .path("sessionId")
        .asText();
  }

  private String createCanvas(Cookie owner, String spaceId, String title) throws Exception {
    String treeVersion =
        json(mvc.perform(
                    get("/api/chat-spaces/{id}/tree", spaceId)
                        .cookie(owner)
                        .header("Origin", ORIGIN))
                .andExpect(status().isOk())
                .andReturn())
            .get("treeVersion")
            .asText();
    String body =
        mapper.writeValueAsString(Map.of("title", title, "expectedTreeVersion", treeVersion));
    return json(postJson("/api/chat-spaces/" + spaceId + "/canvases", owner, body)
            .andExpect(status().isOk())
            .andReturn())
        .get("canvasId")
        .asText();
  }

  private String createBlobNodeCommand(String uploadId) throws Exception {
    return new ClassPathResource("attachment-create-node.json", getClass())
        .getContentAsString(StandardCharsets.UTF_8)
        .formatted(UUID.randomUUID(), UUID.randomUUID(), uploadId);
  }

  private String attachmentMessage(String uploadId) throws Exception {
    return mapper.writeValueAsString(
        new Object[] {Map.of("type", "ATTACHMENT", "uploadId", uploadId)});
  }

  private String textMessage(String text) throws Exception {
    return mapper.writeValueAsString(new Object[] {Map.of("type", "TEXT", "text", text)});
  }

  private ResultActions signSession(Cookie user, String sessionId, String blobId, String action)
      throws Exception {
    return postJson(
        "/api/harness/sessions/" + sessionId + "/blobs/" + blobId + "/" + action, user, "");
  }

  private ResultActions getResource(Cookie user, String sessionId, String blobId) throws Exception {
    return mvc.perform(
        get("/api/harness/sessions/{sessionId}/resources/{resourceId}", sessionId, blobId)
            .cookie(user)
            .header("Origin", ORIGIN));
  }

  private ResultActions postJson(String path, Cookie user, String body) throws Exception {
    MockHttpServletRequestBuilder request =
        post(path)
            .header("Origin", ORIGIN)
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(MediaType.APPLICATION_JSON)
            .content(body);
    if (user != null) {
      request.cookie(user);
    }
    return mvc.perform(request);
  }

  private ResultActions deleteWithOrigin(String path, Cookie user) throws Exception {
    return mvc.perform(delete(path).cookie(user).header("Origin", ORIGIN));
  }

  private Cookie login(String username, String password) throws Exception {
    MvcResult result =
        postJson(
                "/api/auth/login",
                null,
                mapper.writeValueAsString(Map.of("username", username, "password", password)))
            .andExpect(status().isOk())
            .andReturn();
    return result.getResponse().getCookie("studio_session");
  }

  private void createUser(String username) throws Exception {
    postJson(
            "/api/users",
            administrator,
            mapper.writeValueAsString(
                Map.of("username", username, "password", "password-123", "role", "USER")))
        .andExpect(status().isOk());
  }

  private String uploadPath(String id) {
    return "/api/platform/storage/uploads/" + id;
  }

  private String canvasCommandPath(String id) {
    return "/api/canvas/canvases/" + id + "/commands";
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  private long blobRefCount(String blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, UUID.fromString(blobId));
  }

  private record Upload(String id, String blobId) {}
}
