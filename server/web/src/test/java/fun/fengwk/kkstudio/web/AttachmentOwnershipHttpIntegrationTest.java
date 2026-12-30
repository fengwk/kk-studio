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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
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

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.StorageObjectKeys;
import fun.fengwk.kkstudio.studio.ChatSpaceService;
import fun.fengwk.kkstudio.studio.SessionCwdProbe;
import fun.fengwk.kkstudio.web.storage.WebStorageS3TestConfiguration;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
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
  private static final Long ENVIRONMENT_ID = 9007199254741200L;
  private static final String CWD = "/workspace";
  private static final byte[] CONTENT = "real attachment bytes".getBytes(StandardCharsets.UTF_8);

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private InMemoryS3StorageService s3;
  @Autowired private ChatSpaceService chatSpaces;

  @MockitoBean private SessionCwdProbe sessionCwdProbe;
  @MockitoBean private SkillRelay skills;
  @MockitoBean private EnvironmentHostQueries hostQueries;

  private MockMvc mvc;
  private Cookie administrator;
  private Cookie alice;
  private Cookie bob;
  private Long agentId;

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
    Long administratorId = WebAccountTestFixture.adminUserId(jdbc);
    agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            Long.class,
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
    when(hostQueries.agentContext(any(), any(), any(), eq(false)))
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
        1, count("select count(*) from storage_upload where id = ?", Long.valueOf(source.id())));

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
            Long.valueOf(bobSession),
            Long.valueOf(blobId)));

    // The same upload remains consumable by its owner after the rejected cross-user attempt.
    JsonNode created =
        json(
            createSession(alice, aliceSpace, attachmentMessage(source.id()))
                .andExpect(status().isOk())
                .andReturn());
    String aliceSession = created.required("sessionId").asString();
    assertEquals(
        1,
        count(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            Long.valueOf(aliceSession),
            Long.valueOf(blobId)));
    // A bare Blob and Session pair never authorizes a read, even for the Session owner.
    String legacy = "/api/harness/sessions/" + aliceSession;
    postJson(legacy + "/blobs/" + blobId + "/download-url", alice, "")
        .andExpect(status().isNotFound());
    postJson(legacy + "/blobs/" + blobId + "/preview-url", alice, "")
        .andExpect(status().isNotFound());
    mvc.perform(get(legacy + "/resources/" + blobId).cookie(alice))
        .andExpect(status().isNotFound());

    Upload disposable = complete(alice, upload(alice, "delete-me.txt"));
    deleteWithOrigin(uploadPath(disposable.id()), alice).andExpect(status().isNoContent());

    // The real Thread endpoint is the ACL witness; possession of its file token is independent.
    String threadPath = "/api/harness/threads/" + created.required("threadId").asString();
    mvc.perform(get(threadPath).cookie(alice)).andExpect(status().isOk());
    mvc.perform(get(threadPath).cookie(bob)).andExpect(status().isNotFound());
    String token = token(aliceSession, blobId);
    getResource(null, token).andExpect(status().isUnauthorized());
    signFile(null, token, "download-url").andExpect(status().isUnauthorized());
    signFile(null, token, "preview-url").andExpect(status().isUnauthorized());
    signFile(bob, token, "download-url").andExpect(status().isOk());
    // Text blobs do not generate previews; supply the presigned object's target in this fixture.
    s3.putDirect(StorageObjectKeys.blobPreview(Long.valueOf(blobId)), CONTENT, "image/webp");
    signFile(bob, token, "preview-url").andExpect(status().isOk());
    assertResourceBytes(bob, token);

    Long bobId = userId("attach-owner-b");
    addMember(aliceSpace, bobId);
    mvc.perform(get(threadPath).cookie(bob)).andExpect(status().isOk());
    deleteWithOrigin("/api/chat-spaces/" + aliceSpace + "/members/" + bobId, administrator)
        .andExpect(status().isOk());
    mvc.perform(get(threadPath).cookie(bob)).andExpect(status().isNotFound());
    assertResourceBytes(bob, token);

    postJson("/api/auth/logout", bob, "").andExpect(status().isNoContent());
    getResource(bob, token).andExpect(status().isUnauthorized());
    signFile(alice, UUID.randomUUID().toString(), "download-url").andExpect(status().isNotFound());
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
            Long.valueOf(session),
            Long.valueOf(omitted.blobId())));
    assertEquals(1, blobRefCount(omitted.blobId()));
    assertEquals(1, blobRefCount(kept.blobId()));
    assertEquals(
        1, count("select count(*) from storage_upload where cleanup_requested_at is null"));
    signFile(bob, token(session, kept.blobId()), "download-url").andExpect(status().isOk());
    assertEquals(
        0,
        count(
            "select count(*) from storage_file_grant where blob_id = ?",
            Long.valueOf(omitted.blobId())));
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
    s3.putDirect(StorageObjectKeys.uploadOriginal(Long.valueOf(id)), bytes, "image/png");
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
    String aliceToken = token(aliceSession, blobId);

    // Bob gets an independent, consumable upload only after submitting the matching bytes.
    putBytes(bobPending, CONTENT);
    Upload bobUpload = complete(bob, new Upload(bobPending, null));
    assertEquals(blobId, bobUpload.blobId());
    assertEquals(1, count("select count(*) from storage_blob"));
    String originalKey = StorageObjectKeys.blobOriginal(Long.valueOf(blobId));
    assertEquals(
        Set.of(originalKey),
        s3.keys().stream().filter(key -> key.startsWith("blobs/")).collect(toUnmodifiableSet()));
    assertEquals(3, blobRefCount(blobId));

    String bobSpace = createSpace("Bob", "attach-owner-b");
    String bobSession = createdSessionId(bob, bobSpace, attachmentMessage(bobUpload.id()));
    assertEquals(3, blobRefCount(blobId));
    String bobToken = token(bobSession, blobId);
    assertNotEquals(aliceToken, bobToken);
    signFile(bob, bobToken, "download-url").andExpect(status().isOk());

    // A different Session's hold preserves the shared credential, but a READY upload alone does
    // not.
    deleteLastBranch(alice, aliceSpace, aliceSession);
    assertEquals(2, blobRefCount(blobId));
    assertResourceBytes(bob, aliceToken);
    deleteLastBranch(bob, bobSpace, bobSession);
    assertEquals(1, blobRefCount(blobId));
    assertEquals(
        Long.valueOf(blobId),
        jdbc.queryForObject(
            "select blob_id from storage_upload where id = ? and cleanup_requested_at is null",
            Long.class,
            Long.valueOf(reuse.required("id").asString())));
    signFile(bob, bobToken, "download-url").andExpect(status().isNotFound());
    signFile(bob, aliceToken, "download-url").andExpect(status().isNotFound());
    signFile(bob, aliceToken, "preview-url").andExpect(status().isNotFound());
    getResource(bob, aliceToken).andExpect(status().isNotFound());
    assertEquals(
        0,
        count("select count(*) from storage_file_grant where blob_id = ?", Long.valueOf(blobId)));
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
    s3.putDirect(StorageObjectKeys.uploadOriginal(Long.valueOf(id)), bytes, "text/plain");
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

  private String createSpace(String title, String username) throws Exception {
    Long administratorId = WebAccountTestFixture.adminUserId(jdbc);
    var space = chatSpaces.create(administratorId, title + " chat");
    Long recipient = userId(username);
    chatSpaces.putMember(administratorId, space.id(), recipient);
    for (String asset : List.of("environments/" + ENVIRONMENT_ID, "agents/" + agentId)) {
      mvc.perform(
              put("/api/platform/" + asset + "/shares/" + recipient)
                  .cookie(administrator)
                  .header("Origin", ORIGIN))
          .andExpect(status().isNoContent());
    }
    return space.id().toString();
  }

  private Long userId(String username) {
    return jdbc.queryForObject(
        "select id from user_account where username = ?", Long.class, username);
  }

  private void addMember(String spaceId, Long userId) {
    chatSpaces.putMember(WebAccountTestFixture.adminUserId(jdbc), Long.valueOf(spaceId), userId);
  }

  private ResultActions createSession(Cookie owner, String spaceId, String message)
      throws Exception {
    String contents = message.startsWith("[") ? message : textMessage(message);
    String body =
        mapper.writeValueAsString(
            Map.of(
                "title",
                "Attachment session",
                "environmentId",
                ENVIRONMENT_ID.toString(),
                "cwd",
                CWD,
                "workspaceMode",
                "EXISTING",
                "agentId",
                agentId.toString(),
                "contents",
                mapper.readTree(contents)));
    return postJson("/api/chat-spaces/" + spaceId + "/sessions", owner, body);
  }

  private String createdSessionId(Cookie owner, String spaceId, String contents) throws Exception {
    return json(createSession(owner, spaceId, contents).andExpect(status().isOk()).andReturn())
        .path("sessionId")
        .asText();
  }

  private String attachmentMessage(String uploadId) throws Exception {
    return mapper.writeValueAsString(
        new Object[] {Map.of("type", "ATTACHMENT", "uploadId", uploadId)});
  }

  private String textMessage(String text) throws Exception {
    return mapper.writeValueAsString(new Object[] {Map.of("type", "TEXT", "text", text)});
  }

  private String token(String sessionId, String blobId) {
    return jdbc.queryForObject(
        """
        select t.value from harness_thread_command c
        join harness_thread h on h.id = c.thread_id
        cross join lateral jsonb_array_elements_text(jsonb_path_query_array(c.payload, '$.**.fileToken')) t(value)
        join storage_file_grant g on g.token_hash = encode(sha256(convert_to(t.value,'UTF8')), 'hex')
        where h.session_id = ? and g.blob_id = ? limit 1
        """,
        String.class,
        Long.valueOf(sessionId),
        Long.valueOf(blobId));
  }

  private ResultActions signFile(Cookie user, String token, String action) throws Exception {
    return postJson("/api/harness/files/" + action + "?fileToken=" + token, user, "");
  }

  private ResultActions getResource(Cookie user, String token) throws Exception {
    var request = get("/api/harness/files").param("fileToken", token).header("Origin", ORIGIN);
    if (user != null) {
      request.cookie(user);
    }
    return mvc.perform(request);
  }

  private void assertResourceBytes(Cookie user, String token) throws Exception {
    var stream = getResource(user, token).andExpect(request().asyncStarted()).andReturn();
    mvc.perform(asyncDispatch(stream))
        .andExpect(status().isOk())
        .andExpect(content().bytes(CONTENT));
  }

  private void deleteLastBranch(Cookie actor, String spaceId, String sessionId) throws Exception {
    var branch =
        jdbc.queryForMap(
            "select t.id,t.name,t.version,c.payload->>'identity' as control from harness_thread t join harness_thread_command c on c.thread_id=t.id where t.session_id=? and t.kind='USER' and c.payload->>'identity' is not null",
            Long.valueOf(sessionId));
    postJson(
            "/api/harness/threads/" + branch.get("id") + "/stop",
            actor,
            mapper.writeValueAsString(
                Map.of(
                    "controlId",
                    branch.get("control"),
                    "stopRequestId",
                    UUID.randomUUID().toString(),
                    "expectedVersion",
                    branch.get("version"))))
        .andExpect(status().isAccepted());
    String path = "/api/chat-spaces/" + spaceId + "/threads/" + branch.get("id");
    String confirmation = "Attachment session/" + branch.get("name");
    mvc.perform(
            delete(path)
                .cookie(administrator)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(
                        Map.of("confirmation", confirmation, "lastBranch", true))))
        .andExpect(status().isNoContent());
    assertEquals(
        0, count("select count(*) from harness_session where id=?", Long.valueOf(sessionId)));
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
    } else {
      request.header("X-Studio-Client", "automation");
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

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  private long blobRefCount(String blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Long.class, Long.valueOf(blobId));
  }

  private record Upload(String id, String blobId) {}
}
