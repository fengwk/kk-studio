package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.result.TextArtifactMetadata;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.ToolOutcomeMaterializationException;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.HarnessPostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.orchestration.UserMessageContentPreparer;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.StorageS3TestConfiguration;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** READY upload 到 durable Tool history 的真实 PostgreSQL 原子转移契约。 */
@Import(StorageS3TestConfiguration.class)
@TestPropertySource(
    properties = {
      "kk-studio.storage.s3.endpoint=http://minio.example.local:9000",
      "kk-studio.storage.s3.public-endpoint=https://cdn.example.com",
      "kk-studio.storage.s3.region=us-east-1",
      "kk-studio.storage.s3.bucket=test-bucket",
      "kk-studio.storage.s3.access-key=local-test-access-key",
      "kk-studio.storage.s3.secret-key=local-test-secret-key"
    })
class GlobalStorageToolResultHistoryMaterializerIntegrationTest
    extends HarnessPostgresSpringTestSupport {

  private static final Long SESSION_ID = 7001L;
  private static final UUID UNISSUED_TOKEN = new UUID(1, 1);

  @Autowired private GlobalStorageToolResultHistoryMaterializer materializer;
  @Autowired private StorageUploadService uploadService;
  @Autowired private SessionBlobRefManager refManager;
  @Autowired private StorageFileGrants grants;
  @Autowired private StorageBlobManager blobManager;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  private TransactionTemplate transaction;

  @BeforeEach
  void setUp() {
    s3Storage.clear();
    transaction = new TransactionTemplate(transactionManager);
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, ?, current_timestamp)",
        SESSION_ID,
        "tool-history-test");
  }

  @Test
  void consumesReadyUploadWithoutObjectIo() {
    // Gateway 已完成对象准备；持有 Harness 事务的物化阶段只转移数据库引用。
    byte[] bytes = "hello\nworld".getBytes(StandardCharsets.UTF_8);
    StorageUploadService.StagedUpload staged = stage("result.txt", "text/plain", bytes);
    s3Storage.clearNetworkCalls();

    ToolResult stable =
        inTransaction(
            new ToolResult(
                "call-1",
                List.of(
                    new ResourceResultContent(
                        ref(staged), "hello\nworld", new TextArtifactMetadata(bytes.length, 2))),
                false,
                "{}"));

    ResourceResultContent content =
        assertInstanceOf(ResourceResultContent.class, stable.contents().getFirst());
    assertEquals(staged.blobId(), grants.resolve(content.resource().fileToken()).orElseThrow());
    assertEquals("result.txt", content.resource().name());
    assertEquals("hello\nworld", content.preview());
    assertEquals(bytes.length, content.resource().size());
    assertEquals(2L, content.textMetadata().totalLines());
    assertEquals(0, s3Storage.networkCalls().size());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            Integer.class,
            SESSION_ID,
            staged.blobId()));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from storage_upload"
                + " where id = ? and cleanup_requested_at is not null",
            Integer.class,
            staged.uploadId()));
  }

  @Test
  void laterInvalidResourceRollsBackEarlierOwnershipTransfer() {
    // 同一 ToolResult 的后置引用校验失败时，前置 retain/delete 必须与 Entry 一起整体回滚。
    StorageUploadService.StagedUpload first =
        stage("first.bin", "application/octet-stream", new byte[] {1});
    StorageUploadService.StagedUpload second =
        stage("second.bin", "application/octet-stream", new byte[] {2});
    ResourceRef invalidSecond =
        new ResourceRef(
            ResourceRef.blobUploadUri(second.uploadId()),
            second.mediaType(),
            second.filename(),
            second.sizeBytes(),
            "a".repeat(64));

    assertThrows(
        ToolOutcomeMaterializationException.class,
        () ->
            inTransaction(
                new ToolResult(
                    "call-1",
                    List.of(
                        new ResourceResultContent(ref(first)),
                        new ResourceResultContent(invalidSecond)),
                    false,
                    "{}")));

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from session_blob_ref where session_id = ?",
            Integer.class,
            SESSION_ID));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_upload"
                + " where id in (?, ?) and cleanup_requested_at is not null",
            Integer.class,
            first.uploadId(),
            second.uploadId()));
  }

  @Test
  void rejectsTextReferenceWithoutValidFileToken() {
    StorageUploadService.StagedUpload staged =
        stage("private.txt", "text/plain", "private".getBytes(StandardCharsets.UTF_8));
    String text = ResourceRef.sessionResourceUri(UNISSUED_TOKEN);

    assertThrows(
        ToolOutcomeMaterializationException.class,
        () ->
            inTransaction(
                new ToolResult("call-1", List.of(new TextResultContent(text)), false, "{}")));

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            Integer.class,
            SESSION_ID,
            staged.blobId()));
  }

  @Test
  void secondUsersToolResultRequiresValidFileTokenForNewHold() {
    TwoUserSessions users = createTwoUserSessions();
    StorageUploadService.StagedUpload staged =
        stage("first-user.txt", "text/plain", "private".getBytes(StandardCharsets.UTF_8));
    UUID fileToken = issueForFirstSession(staged.blobId());

    assertThrows(
        ToolOutcomeMaterializationException.class,
        () ->
            inTransaction(
                users.secondSession(),
                new ToolResult(
                    "call-1",
                    List.of(new TextResultContent(ResourceRef.sessionResourceUri(UNISSUED_TOKEN))),
                    false,
                    "{}")));

    assertEquals(1, countSessionRef(SESSION_ID, staged.blobId()));
    assertEquals(0, countSessionRef(users.secondSession(), staged.blobId()));

    String link = ResourceRef.sessionResourceUri(fileToken);
    var inconsistent =
        new ResourceRef(
            link, "application/pdf", staged.filename(), staged.sizeBytes(), staged.sha256());
    var error =
        assertThrows(
            ToolOutcomeMaterializationException.class,
            () ->
                inTransaction(
                    users.secondSession(),
                    new ToolResult(
                        "call-1", List.of(new ResourceResultContent(inconsistent)), false, "{}")));
    assertEquals("session resource failed integrity validation", error.getMessage());
    assertEquals(0, countSessionRef(users.secondSession(), staged.blobId()));

    var result = new ToolResult("call-1", List.of(new TextResultContent(link)), false, "{}");
    assertEquals(result, inTransaction(users.secondSession(), result));
    assertEquals(1, countSessionRef(SESSION_ID, staged.blobId()));
    assertEquals(1, countSessionRef(users.secondSession(), staged.blobId()));
  }

  @Test
  void secondUsersMessageRequiresValidFileTokenForNewHold() {
    TwoUserSessions users = createTwoUserSessions();
    StorageUploadService.StagedUpload staged =
        stage("first-user.txt", "text/plain", "private".getBytes(StandardCharsets.UTF_8));
    UUID fileToken = issueForFirstSession(staged.blobId());
    var messageUploads = mock(StorageUploadService.class);
    UserMessageContentPreparer preparer =
        new UserMessageContentPreparer(
            refManager, blobManager, messageUploads, () -> ImageInputTier.P720, () -> 2, grants);
    var unknown = AgentMessage.user(ResourceRef.sessionResourceUri(UNISSUED_TOKEN));
    var missing =
        assertThrows(
            DomainException.class,
            () ->
                transaction.execute(
                    status ->
                        preparer.prepare(
                            users.secondUser(), users.secondSession(), unknown, null)));
    assertEquals("RESOURCE_NOT_FOUND", missing.reason());
    assertEquals(1, countSessionRef(SESSION_ID, staged.blobId()));
    assertEquals(0, countSessionRef(users.secondSession(), staged.blobId()));

    var shared = AgentMessage.user(ResourceRef.sessionResourceUri(fileToken));
    assertEquals(
        shared,
        transaction.execute(
            status -> preparer.prepare(users.secondUser(), users.secondSession(), shared, null)));
    assertEquals(1, countSessionRef(SESSION_ID, staged.blobId()));
    assertEquals(1, countSessionRef(users.secondSession(), staged.blobId()));
    verifyNoInteractions(messageUploads);
  }

  @Test
  void requiresCallerTransaction() {
    StorageUploadService.StagedUpload staged =
        stage("result.bin", "application/octet-stream", new byte[] {1});

    assertThrows(
        IllegalTransactionStateException.class,
        () ->
            materializer.materialize(
                SESSION_ID,
                "tool",
                new ToolResult(
                    "call-1", List.of(new ResourceResultContent(ref(staged))), false, "{}")));
  }

  private UUID issueForFirstSession(Long blobId) {
    return transaction.execute(
        status -> {
          refManager.retainRef(SESSION_ID, blobId);
          return grants.issue(blobId);
        });
  }

  private StorageUploadService.StagedUpload stage(
      String filename, String mediaType, byte[] content) {
    return uploadService.stage(
        filename, mediaType, new ByteArrayInputStream(content), Math.max(1, content.length));
  }

  private static ResourceRef ref(StorageUploadService.StagedUpload staged) {
    return new ResourceRef(
        ResourceRef.blobUploadUri(staged.uploadId()),
        staged.mediaType(),
        staged.filename(),
        staged.sizeBytes(),
        staged.sha256());
  }

  private TwoUserSessions createTwoUserSessions() {
    Long firstUser = nextTestId();
    Long secondUser = nextTestId();
    Long firstSpace = nextTestId();
    Long secondSpace = nextTestId();
    Long firstGroup = nextTestId();
    Long secondGroup = nextTestId();
    Long firstEnvironment = nextTestId();
    Long secondEnvironment = nextTestId();
    Long secondSession = nextTestId();
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'x', 'USER'), (?, ?, 'x', 'USER')",
        firstUser,
        "first-" + firstUser,
        secondUser,
        "second-" + secondUser);
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, ?, current_timestamp)",
        secondSession,
        "second-user-session");
    jdbc.update(
        "insert into environment (id, owner_user_id, name, registration_token_hash, config)"
            + " values (?, ?, 'first', ?, '{}'::jsonb), (?, ?, 'second', ?, '{}'::jsonb)",
        firstEnvironment,
        firstUser,
        "a".repeat(64),
        secondEnvironment,
        secondUser,
        "b".repeat(64));
    jdbc.update(
        "insert into chat_space (id, title) values (?, 'First'), (?, 'Second')",
        firstSpace,
        secondSpace);
    jdbc.update(
        "insert into chat_space_member (space_id, user_id, role)"
            + " values (?, ?, 'OWNER'), (?, ?, 'OWNER')",
        firstSpace,
        firstUser,
        secondSpace,
        secondUser);
    jdbc.update(
        "insert into chat_space_group (id, space_id, kind, name) values (?, ?, 'ROOT', 'Root'), (?, ?, 'ROOT', 'Root')",
        firstGroup,
        firstSpace,
        secondGroup,
        secondSpace);
    jdbc.update(
        "insert into chat_space_session"
            + " (workspace_mode, space_id, group_id, position, session_id, created_by_user_id, environment_id, cwd)"
            + " values ('EXISTING', ?, ?, 0, ?, ?, ?, '/workspace'), ('EXISTING', ?, ?, 0, ?, ?, ?, '/workspace')",
        firstSpace,
        firstGroup,
        SESSION_ID,
        firstUser,
        firstEnvironment,
        secondSpace,
        secondGroup,
        secondSession,
        secondUser,
        secondEnvironment);
    assertEquals(firstUser, spaceOwner(SESSION_ID));
    assertEquals(secondUser, spaceOwner(secondSession));
    return new TwoUserSessions(firstUser, secondUser, secondSession);
  }

  private Long spaceOwner(Long sessionId) {
    return jdbc.queryForObject(
        "select m.user_id from chat_space_session i"
            + " join chat_space_member m on m.space_id = i.space_id"
            + " where i.session_id = ? and m.role = 'OWNER'",
        Long.class,
        sessionId);
  }

  private record TwoUserSessions(Long firstUser, Long secondUser, Long secondSession) {}

  private int countSessionRef(Long sessionId, Long blobId) {
    return jdbc.queryForObject(
        "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
        Integer.class,
        sessionId,
        blobId);
  }

  private ToolResult inTransaction(ToolResult result) {
    return inTransaction(SESSION_ID, result);
  }

  private ToolResult inTransaction(Long sessionId, ToolResult result) {
    return transaction.execute(status -> materializer.materialize(sessionId, "tool", result));
  }
}
