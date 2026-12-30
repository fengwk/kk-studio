package fun.fengwk.kkstudio.platform.storage;

import static fun.fengwk.kkstudio.platform.storage.TestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.settings.StudioNoiseKeys;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageUploadRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Reference;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptRepository;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

class TempUploadReceiptPostgresIntegrationTest extends PostgresSpringTestSupport {
  private static final String SHA256 = "a".repeat(64);
  private static final String CREATION_KEY_HASH = "b".repeat(64);
  private static final String CWD = "/work/chat";

  @Autowired private TempUploadReceiptService service;
  @Autowired private TempRelayAuthorization authorization;
  @Autowired private TempUploadReceiptRepository receipts;
  @Autowired private StorageUploadRepository blobUploads;
  @Autowired private SessionBlobRefManager refManager;
  @Autowired private StudioNoiseKeys identity;
  @Autowired private StorageFileGrants grants;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;
  // Exercise the port's access decision without loading the downstream ChatSpace composition root.
  @MockitoBean private SpaceAccess access;
  // The platform-only context does not have the product ports used by unrelated execution calls.
  @MockitoBean private SpaceRelations relations;
  @MockitoBean private PluginCatalogRuntime pluginCatalog;
  @MockitoBean private StorageMaintenance maintenance;

  private final Long owner = nextId();
  private final Long space = nextId();
  private final Long env = nextId();
  private final Long session = nextId();
  private final Long threadA = nextId();
  private Long rootEntryId;
  private TransactionTemplate tx;

  @BeforeEach
  void createTarget() {
    tx = new TransactionTemplate(transactionManager);
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, 'uploader', 'x', 'USER')",
        owner);
    jdbc.update("insert into chat_space(id, title) values (?, 'Target')", space);
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, 'target', '{}'::jsonb)",
        env,
        owner);
    jdbc.update(
        "insert into harness_session(id, title, created_at) values (?, 'Target session', now())",
        session);
    Long group = nextId();
    jdbc.update(
        "insert into chat_space_group(id,space_id,kind,name) values (?,?,'ROOT','Root')",
        group,
        space);
    jdbc.update(
        """
        insert into chat_space_session(workspace_mode, space_id, group_id, position, session_id, created_by_user_id, environment_id, cwd)
        values ('EXISTING',?, ?, 0, ?, ?, ?, ?)
        """,
        space,
        group,
        session,
        owner,
        env,
        CWD);
    rootEntryId = nextId();
    jdbc.update(
        "insert into harness_entry(id,session_id,parent_entry_id,kind,payload,path_turn_count,path_tool_call_count) values (?,?,null,'ROOT','{}',0,0)",
        rootEntryId,
        session);
    insertRootThread(session, threadA, "root-a");
  }

  @Test
  void sameEntryRegistrationWaitsForTheWinnerAndConflictingFactsDoNotOverwrite() throws Exception {
    Registration input = publication(existingSession());
    var winnerId = new AtomicReference<Long>();
    Long id =
        whileWinnerUncommitted(
            () -> winnerId.set(service.register(input)), () -> service.register(input));
    assertEquals(winnerId.get(), id);
    assertEquals(id, service.register(input));
    var changed =
        new Registration(
            input.binding(),
            input.managedEntryId(),
            input.filename(),
            input.mediaType(),
            input.sizeBytes() + 1,
            input.sha256(),
            input.expiresAt());
    assertEquals(
        "TEMP_RECEIPT_CONFLICT",
        assertThrows(DomainException.class, () -> service.register(changed)).reason());
    assertEquals(input, receipts.find(id).orElseThrow().registration());
    expire(id);
    assertEquals(
        "TEMP_RECEIPT_UNAVAILABLE",
        assertThrows(DomainException.class, () -> service.register(input)).reason());
  }

  @Test
  void allSendBindingsAreCheckedBeforeMutatingTheReceipt() {
    Binding target = existingSession();
    Registration input = publication(target);
    Long id = service.register(input);
    for (Binding mismatch :
        List.of(
            new Binding(nextId(), space, session, threadA, null, env, CWD),
            new Binding(owner, nextId(), session, threadA, null, env, CWD),
            new Binding(owner, space, nextId(), threadA, null, env, CWD),
            new Binding(owner, space, null, null, CREATION_KEY_HASH, env, CWD),
            new Binding(owner, space, session, threadA, null, nextId(), CWD),
            new Binding(owner, space, session, threadA, null, env, "/another/cwd"))) {
      assertReason("TEMP_RECEIPT_BINDING_MISMATCH", id, mismatch);
      assertFalse(receipts.find(id).orElseThrow().consumed());
    }
    Reference reference = consume(id, target);
    assertEquals(
        ".kk-studio/temp/"
            + identity.deploymentId()
            + "/"
            + env
            + "/"
            + input.managedEntryId()
            + "/notes.txt",
        reference.relativePath());
    assertEquals(CWD, reference.cwd());
    assertTrue(receipts.find(id).orElseThrow().consumed());
  }

  @Test
  void newSessionUsesTheCreationKeyHashAndConsumptionRollsBackWithSend() {
    // Consumption records the actual Session without changing the original publication facts.
    Binding target = new Binding(owner, space, null, null, CREATION_KEY_HASH, env, CWD);
    Registration input = publication(target);
    Long id = service.register(input);
    assertReason(
        "TEMP_RECEIPT_BINDING_MISMATCH",
        id,
        new Binding(owner, space, null, null, SHA256, env, CWD));
    assertThrows(
        IllegalTransactionStateException.class,
        () -> service.consume(id, target, session, threadA));
    tx.executeWithoutResult(
        status -> {
          assertEquals(
              input.managedEntryId(),
              service.consume(id, target, session, threadA).managedEntryId());
          status.setRollbackOnly();
        });
    assertNull(receipts.find(id).orElseThrow().consumedBySessionId());
    assertNull(
        jdbc.queryForObject(
            "select target_session_id from temp_upload where id = ?", Long.class, id));
    assertEquals(input.managedEntryId(), consume(id, target).managedEntryId());
    assertEquals(session, receipts.find(id).orElseThrow().consumedBySessionId());
    assertEquals(
        session,
        jdbc.queryForObject(
            "select consumed_session_id from temp_upload where id = ?", Long.class, id));
    assertEquals(id, service.register(input));
    assertReason("TEMP_RECEIPT_CONSUMED", id, target);
  }

  @Test
  void concurrentConsumptionWaitsForTheWinnerAndOnlyOneCommits() throws Exception {
    Binding target = existingSession();
    Registration input = publication(target);
    Long id = service.register(input);
    String rivalReason =
        whileWinnerUncommitted(
            () ->
                assertEquals(
                    input.managedEntryId(),
                    service.consume(id, target, session, threadA).managedEntryId()),
            () -> assertThrows(DomainException.class, () -> consume(id, target)).reason());
    assertEquals("TEMP_RECEIPT_CONSUMED", rivalReason);
    assertTrue(receipts.find(id).orElseThrow().consumed());
    assertEquals(0, jdbc.queryForObject("select count(*) from storage_blob", Integer.class));
    assertEquals(
        0, jdbc.queryForObject("select count(*) from storage_object_cleanup", Integer.class));
  }

  @Test
  void readChecksCurrentEnvironmentAccessAndExpiryEvenAfterConsumption() {
    Long id = service.register(publication(existingSession()));
    Long reader = nextId();
    assertEquals(
        "TEMP_RECEIPT_READ_FORBIDDEN",
        assertThrows(DomainException.class, () -> authorization.authorizeRead(reader, nextId(), id))
            .reason());
    verifyNoInteractions(access);
    when(access.canUseEnv(reader, env, space)).thenReturn(true, false);
    assertEquals(consume(id, existingSession()), authorization.authorizeRead(reader, space, id));
    assertEquals(
        "TEMP_RECEIPT_READ_FORBIDDEN",
        assertThrows(DomainException.class, () -> authorization.authorizeRead(reader, space, id))
            .reason());
    expire(id);
    when(access.canUseEnv(reader, env, space)).thenReturn(true);
    assertEquals(
        "TEMP_RECEIPT_EXPIRED",
        assertThrows(DomainException.class, () -> authorization.authorizeRead(reader, space, id))
            .reason());
    assertEquals(1, receipts.deleteExpiredBatch());
    assertUnavailableForRead(reader, id);
  }

  @Test
  void archiveRequiresActiveReceiptAcceptedByTheSameSession() {
    Long id = service.register(publication(existingSession()));
    when(access.canUseEnv(owner, env, space)).thenReturn(true);
    assertEquals(
        "TEMP_ARCHIVE_SCOPE",
        assertThrows(
                DomainException.class,
                () -> authorization.authorizeArchive(owner, space, session, id))
            .reason());
    Reference consumed = consume(id, existingSession());
    var source = authorization.authorizeArchive(owner, space, session, id);
    assertEquals(consumed, source.reference());
    assertEquals(threadA, source.rootThreadId());
    assertEquals(
        "TEMP_ARCHIVE_SCOPE",
        assertThrows(
                DomainException.class,
                () -> authorization.authorizeArchive(owner, space, nextId(), id))
            .reason());
    expire(id);
    assertEquals(
        "TEMP_RECEIPT_EXPIRED",
        assertThrows(
                DomainException.class,
                () -> authorization.authorizeArchive(owner, space, session, id))
            .reason());
  }

  @Test
  void cleanupUsesTempExpiryAndBlobWorkflowNeverSeesTheReceipt() {
    Binding target = existingSession();
    Long live = service.register(publication(target));
    Long used = service.register(publication(target));
    Long expired = service.register(publication(target));
    consume(used, target);
    expire(expired);
    assertReason("TEMP_RECEIPT_UNAVAILABLE", expired, target);
    assertFalse(receipts.find(expired).orElseThrow().consumed());
    Long blobUpload = nextId();
    jdbc.update(
        """
        insert into storage_upload(id, candidate_blob_id, filename, declared_media_type, declared_size_bytes, declared_sha256)
        values (?, ?, 'blob.txt', 'text/plain', 1, ?)
        """,
        blobUpload,
        nextId(),
        SHA256);
    assertReason("TEMP_RECEIPT_UNAVAILABLE", blobUpload, target);

    Instant now = Instant.now();
    UUID token = UUID.randomUUID();
    assertEquals(
        List.of(blobUpload), blobUploads.listCleanupCandidateIds(16, now, now.plusSeconds(60)));
    assertNull(blobUploads.getById(live));
    tx.executeWithoutResult(
        status -> {
          assertNull(blobUploads.getByIdForUpdate(live));
          assertNull(blobUploads.getOwnedByIdForUpdate(live, owner));
          assertFalse(blobUploads.recordPresignedPutExpiry(live, now.plusSeconds(60)));
          assertFalse(blobUploads.markCleanupRequested(live, now));
          assertFalse(blobUploads.setBlobIdIfNull(live, nextId(), now.minusSeconds(60)));
          assertNull(blobUploads.claimById(live, now, now.plusSeconds(60), token));
          assertFalse(blobUploads.finalizePending(live, token));
        });
    assertEquals(1, receipts.deleteExpiredBatch());
    assertTrue(receipts.find(expired).isEmpty());
    assertFalse(receipts.find(live).orElseThrow().consumed());
    assertTrue(receipts.find(used).orElseThrow().consumed());
    assertEquals(blobUpload, blobUploads.getById(blobUpload).getId());
  }

  @Test
  void sameCwdThreadsRejectSwappedReceiptsAndBranchRemovalPreservesArchives() {
    Long threadB = insertRootThread(session, nextId(), "root-b");
    Binding targetA = new Binding(owner, space, session, threadA, null, env, CWD);
    Binding targetB = new Binding(owner, space, session, threadB, null, env, CWD);
    Registration input = publication(targetA);
    Long idA = service.register(input);

    // Same Session, environment and cwd never substitute for the target public root.
    assertReason("TEMP_RECEIPT_BINDING_MISMATCH", idA, targetB);
    assertFalse(receipts.find(idA).orElseThrow().consumed());
    assertEquals(input.managedEntryId(), consume(idA, targetA).managedEntryId());
    assertEquals(
        threadA, receipts.find(idA).orElseThrow().registration().binding().targetThreadId());

    Long blob = nextId();
    jdbc.update(
        "insert into storage_blob(id,sha256,size_bytes,media_type,ref_count) values (?,?,1,'text/plain',1)",
        blob,
        "c".repeat(64));
    jdbc.update("insert into session_blob_ref(session_id,blob_id) values (?,?)", session, blob);
    jdbc.update(
        "insert into temp_upload_archive(session_id,temp_upload_id,blob_id) values (?,?,?)",
        session,
        idA,
        blob);

    // Removing branch A cascades only its receipt, never the archived Session/Blob hold.
    jdbc.update("delete from harness_thread where id = ?", threadA);
    assertTrue(receipts.find(idA).isEmpty());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from temp_upload_archive where session_id = ? and temp_upload_id = ?",
            Integer.class,
            session,
            idA));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select ref_count from storage_blob where id = ?", Integer.class, blob));

    // Deep deletion of the owning Session removes branch B receipts and releases archive holds.
    Long idB = service.register(publication(targetB));
    tx.executeWithoutResult(
        status -> {
          refManager.releaseRef(session, blob);
          jdbc.update("delete from harness_thread where session_id = ?", session);
          jdbc.update("delete from harness_entry where session_id = ?", session);
          jdbc.update("delete from chat_space_session where session_id = ?", session);
          jdbc.update("delete from harness_session where id = ?", session);
        });
    assertTrue(receipts.find(idB).isEmpty());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from temp_upload_archive where session_id = ?",
            Integer.class,
            session));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select ref_count from storage_blob where id = ?", Integer.class, blob));
  }

  @Test
  void issueWaitsForLastFormalReleaseAndRechecksOwnership() throws Exception {
    Long blob = nextId();
    jdbc.update(
        "insert into storage_blob(id,sha256,size_bytes,media_type,ref_count) values (?,?,1,'text/plain',1)",
        blob,
        SHA256);
    UUID token =
        tx.execute(
            status -> {
              refManager.retainRef(session, blob);
              return grants.issue(blob);
            });
    var failure =
        whileWinnerUncommitted(
            () -> refManager.releaseRef(session, blob),
            () ->
                assertThrows(
                    DomainException.class, () -> tx.execute(status -> grants.issue(blob))));
    assertEquals("file", failure.resource());
    assertTrue(grants.resolve(token).isEmpty());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from storage_file_grant where blob_id = ?", Integer.class, blob));
  }

  private Binding existingSession() {
    return new Binding(owner, space, session, threadA, null, env, CWD);
  }

  private Long insertRootThread(Long sessionId, Long id, String name) {
    jdbc.update(
        "insert into harness_thread(id,session_id,parent_thread_id,head_entry_id,request_hash,name,root_thread_id,kind,execution_control,next_command_sequence,version) values (?,?,null,?,?,?,?,'USER','RUNNABLE',1,0)",
        id,
        sessionId,
        rootEntryId,
        "a".repeat(64),
        name,
        id);
    return id;
  }

  private static Registration publication(Binding target) {
    return new Registration(
        target,
        UUID.randomUUID(),
        "notes.txt",
        "text/plain",
        14,
        SHA256,
        Instant.now().plus(Duration.ofHours(1)));
  }

  private Reference consume(Long id, Binding target) {
    Long destination = target.targetSessionId() == null ? session : target.targetSessionId();
    Long root = target.targetThreadId() == null ? threadA : target.targetThreadId();
    return tx.execute(status -> service.consume(id, target, destination, root));
  }

  private void expire(Long id) {
    jdbc.update(
        """
        update temp_upload set created_at = now() - interval '2 hours',
            consumed_at = case when consumed_at is not null then now() - interval '90 minutes' end,
            expires_at = now() - interval '1 hour' where id = ?
        """,
        id);
  }

  private void assertReason(String reason, Long id, Binding target) {
    assertEquals(reason, assertThrows(DomainException.class, () -> consume(id, target)).reason());
  }

  private void assertUnavailableForRead(Long reader, Long id) {
    assertEquals(
        "TEMP_RECEIPT_UNAVAILABLE",
        assertThrows(DomainException.class, () -> authorization.authorizeRead(reader, space, id))
            .reason());
  }

  // Observe a real PostgreSQL lock wait before allowing the winner to commit; no timing race
  // decides the test.
  private <T> T whileWinnerUncommitted(Runnable winner, Supplier<T> rival) throws Exception {
    var executor = Executors.newSingleThreadExecutor();
    try {
      var result =
          tx.execute(
              status -> {
                int pid = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                winner.run();
                var pending = executor.submit(rival::get);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!pending.isDone() && System.nanoTime() < deadline) {
                  if (jdbc.queryForObject(
                      "select exists (select 1 from pg_stat_activity where ? = any(pg_blocking_pids(pid)))",
                      Boolean.class,
                      pid)) {
                    return pending;
                  }
                  try {
                    Thread.sleep(20);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                  }
                }
                throw new AssertionError("rival did not wait on the winner's transaction");
              });
      return result.get(10, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
  }
}
