package fun.fengwk.kkstudio.harness.runtime.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

class FileExecutionExitJournalTest {

  private static final UUID LEASE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final Instant T0 = Instant.parse("2026-07-01T00:00:00Z");

  @Test
  void invalidTimestampIsIsolatedAndCannotBeOverwritten(@TempDir Path directory)
      throws IOException {
    // 时间解析异常也是单文件损坏，不能逃出 snapshot 阻断健康记录或允许覆盖坏证明。
    ExecutionExitJournalRecord bad =
        record(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    ExecutionExitJournalRecord healthy =
        record(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(bad);
      journal.write(healthy);
      Path entry = directory.resolve(bad.executionId() + ".json");
      String corrupted =
          Files.readString(entry)
              .replace("\"confirmedAt\":\"" + T0 + "\"", "\"confirmedAt\":\"not-an-instant\"");
      Files.writeString(entry, corrupted);

      ExecutionExitJournalSnapshot snapshot = journal.loadAll();
      assertEquals(List.of(healthy), snapshot.records());
      assertSingleFailure(snapshot, ExecutionExitJournalFailure.Reason.CORRUPT);
      assertThrows(ExecutionExitJournalException.class, () -> journal.write(bad));
      assertEquals(corrupted, Files.readString(entry));
    }
  }

  @Test
  void writesCanonicalRecordReusesSameProofAndRejectsConflicts(@TempDir Path directory) {
    UUID executionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      ExecutionExitJournalRecord first =
          record(executionId, threadId, invocationId, ExecutionExitState.STUDIO_EXITED, T0);
      ExecutionExitJournalRecord canonical = journal.write(first);
      assertEquals(first, canonical);

      ExecutionExitJournalRecord repeated =
          record(
              executionId,
              threadId,
              invocationId,
              ExecutionExitState.STUDIO_EXITED,
              T0.plusMillis(500));
      assertEquals(first, journal.write(repeated));
      assertEquals(1, journal.loadAll().records().size());

      ExecutionExitJournalRecord replacedIdentity =
          record(
              executionId,
              threadId,
              UUID.randomUUID(),
              ExecutionExitState.STUDIO_EXITED,
              T0.plusSeconds(1));
      assertThrows(ExecutionExitJournalException.class, () -> journal.write(replacedIdentity));
      ExecutionExitJournalRecord replacedTarget =
          record(executionId, threadId, invocationId, ExecutionExitState.NOT_STARTED, T0);
      assertThrows(ExecutionExitJournalException.class, () -> journal.write(replacedTarget));
      assertEquals(first, journal.loadAll().records().getFirst());
    }
  }

  @Test
  void persistsTurnStartAssociationAndReconstructsExpectedFact(@TempDir Path directory) {
    UUID executionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    UUID turnStartEntryId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    ExecutionExitFact fact =
        ExecutionExitFixtures.fact(
            executionId,
            threadId,
            turnStartEntryId,
            invocationId,
            1,
            LEASE_ID,
            ExecutionExitKind.TOOL,
            null,
            null,
            ExecutionExitState.UNCONFIRMED,
            T0,
            null,
            null);
    ExecutionExitJournalRecord proof =
        ExecutionExitJournalRecord.exitProof(
            fact, ExecutionExitState.OWNER_EXITED, T0.plusMillis(1));
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(proof);
    }
    try (FileExecutionExitJournal reopened = new FileExecutionExitJournal(directory)) {
      ExecutionExitJournalRecord persisted = reopened.loadAll().records().getFirst();
      assertEquals(turnStartEntryId, persisted.identity().turnStartEntryId());
      assertEquals(turnStartEntryId, persisted.expected(T0).identity().turnStartEntryId());
      assertTrue(persisted.identity().equals(fact.identity()));
    }
  }

  @Test
  void enforcesExclusiveDirectoryLockAndPersistsAcrossReopen(@TempDir Path directory) {
    UUID executionId = UUID.randomUUID();
    ExecutionExitJournalRecord record =
        record(
            executionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(record);
      assertThrows(
          ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(directory));
    }
    try (FileExecutionExitJournal reopened = new FileExecutionExitJournal(directory)) {
      assertEquals(record, reopened.loadAll().records().getFirst());
      reopened.delete(executionId);
      assertTrue(reopened.loadAll().records().isEmpty());
    }
  }

  @Test
  void usesOwnerOnlyPermissions(@TempDir Path directory) throws IOException {
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(
          record(
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              ExecutionExitState.STUDIO_EXITED,
              T0));
      if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
        assertEquals(
            PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
        try (var files = Files.list(directory)) {
          for (Path file :
              files.filter(path -> path.getFileName().toString().endsWith(".json")).toList()) {
            assertEquals(
                PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
          }
        }
      }
    }
  }

  @Test
  void corruptRecordIsReportedWithoutBlockingHealthyRecordsOrDeletingFile(@TempDir Path directory)
      throws IOException {
    UUID healthyId = UUID.randomUUID();
    ExecutionExitJournalRecord healthy =
        record(
            healthyId, UUID.randomUUID(), UUID.randomUUID(), ExecutionExitState.STUDIO_EXITED, T0);
    Path corrupt = directory.resolve(UUID.randomUUID() + ".json");
    Files.writeString(corrupt, "{\"executionId\":\"not-a-uuid\"}");
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(healthy);
      ExecutionExitJournalSnapshot snapshot = journal.loadAll();
      assertEquals(List.of(healthy), snapshot.records());
      assertSingleFailure(snapshot, ExecutionExitJournalFailure.Reason.CORRUPT);
    }
    assertTrue(Files.exists(corrupt));
    assertFalse(Files.readString(corrupt).isBlank());
  }

  @Test
  void nonCanonicalUuidRecordIsReportedAndCannotBeOverwritten(@TempDir Path directory)
      throws IOException {
    // 持久化身份只接受 canonical UUID 文本：大写变体可被 UUID.fromString 解析，但仍是损坏记录。
    UUID executionId = UUID.randomUUID();
    ExecutionExitJournalRecord original =
        record(
            executionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(original);
      Path entry = directory.resolve(executionId + ".json");
      String uppercase =
          Files.readString(entry)
              .replace(
                  "\"executionId\":\"" + executionId + "\"",
                  "\"executionId\":\"" + executionId.toString().toUpperCase(Locale.ROOT) + "\"");
      Files.writeString(entry, uppercase);

      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);
      assertThrows(ExecutionExitJournalException.class, () -> journal.write(original));
      assertEquals(uppercase, Files.readString(entry));
    }
  }

  @Test
  void symbolicLinkEntryIsReportedWithoutBlockingHealthyRecords(@TempDir Path directory)
      throws IOException {
    UUID healthyId = UUID.randomUUID();
    ExecutionExitJournalRecord healthy =
        record(
            healthyId, UUID.randomUUID(), UUID.randomUUID(), ExecutionExitState.STUDIO_EXITED, T0);
    Path target = directory.resolve("outside.tmp");
    Files.writeString(target, "{}");
    Path entry = directory.resolve(UUID.randomUUID() + ".json");
    Files.createSymbolicLink(entry, target);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(healthy);
      ExecutionExitJournalSnapshot snapshot = journal.loadAll();
      assertEquals(List.of(healthy), snapshot.records());
      assertSingleFailure(snapshot, ExecutionExitJournalFailure.Reason.INVALID_FILE_TYPE);
    }
    assertTrue(Files.isSymbolicLink(entry));
  }

  @Test
  void recordRejectsEvidenceThatDoesNotMatchItsKind() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            record(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                ExecutionExitState.REMOTE_ACKNOWLEDGED,
                T0));
  }

  @Test
  void failedLockProbeIsClosedBeforeTheDirectoryCanBeReused(@TempDir Path directory)
      throws IOException {
    Path lockPath = directory.resolve(".lock");
    try (FileChannel channel =
            FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock ignored = channel.lock()) {
      assertThrows(
          ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(directory));
    }
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(
          record(
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              ExecutionExitState.STUDIO_EXITED,
              T0));
      assertEquals(1, journal.loadAll().records().size());
    }
  }

  @Test
  void constructorRejectsInvalidDirectoryShapesAndCreatesNestedDirectory(@TempDir Path parent)
      throws IOException {
    Path regularFile = parent.resolve("regular");
    Files.writeString(regularFile, "x");
    assertThrows(
        ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(regularFile));

    Path link = parent.resolve("link");
    Files.createSymbolicLink(link, parent);
    assertThrows(ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(link));

    Path lockDirectory = parent.resolve("lock-directory");
    Files.createDirectories(lockDirectory);
    Files.createDirectory(lockDirectory.resolve(".lock"));
    assertThrows(
        ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(lockDirectory));

    Path nested = parent.resolve("nested/a/b");
    try (FileExecutionExitJournal ignored = new FileExecutionExitJournal(nested)) {
      assertTrue(Files.isDirectory(nested));
    }

    Path blockedParent = parent.resolve("blocked");
    Files.writeString(blockedParent, "x");
    assertThrows(
        ExecutionExitJournalException.class,
        () -> new FileExecutionExitJournal(blockedParent.resolve("child")));
  }

  @Test
  void writeRejectsCorruptExistingTargetWithoutReplacingIt(@TempDir Path directory)
      throws IOException {
    UUID executionId = UUID.randomUUID();
    Path target = directory.resolve(executionId + ".json");
    Files.writeString(target, "{}");
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      assertThrows(
          ExecutionExitJournalException.class,
          () ->
              journal.write(
                  record(
                      executionId,
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      ExecutionExitState.STUDIO_EXITED,
                      T0)));
    }
    assertEquals("{}", Files.readString(target));
  }

  @Test
  void writeRejectsUnreadableExistingTargetWithoutReplacingIt(@TempDir Path directory)
      throws IOException {
    assumePosixNonRoot(directory);
    UUID executionId = UUID.randomUUID();
    Path target = directory.resolve(executionId + ".json");
    Files.writeString(target, "{}");
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("---------"));
      try {
        assertThrows(
            ExecutionExitJournalException.class,
            () ->
                journal.write(
                    record(
                        executionId,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        ExecutionExitState.STUDIO_EXITED,
                        T0)));
      } finally {
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
      }
    }
    assertEquals("{}", Files.readString(target));
  }

  @Test
  void writeAndDeleteReportNonRegularTarget(@TempDir Path directory) throws IOException {
    UUID executionId = UUID.randomUUID();
    Path target = directory.resolve(executionId + ".json");
    Files.createDirectories(target);
    Files.writeString(target.resolve("child"), "x");

    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      assertThrows(
          ExecutionExitJournalException.class,
          () ->
              journal.write(
                  record(
                      executionId,
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      ExecutionExitState.STUDIO_EXITED,
                      T0)));
      assertThrows(ExecutionExitJournalException.class, () -> journal.delete(executionId));
      assertTrue(Files.isDirectory(target));
    }
  }

  @Test
  void loadAllReportsRecordStoredUnderAnotherExecutionId(@TempDir Path directory)
      throws IOException {
    UUID executionId = UUID.randomUUID();
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(
          record(
              executionId,
              UUID.randomUUID(),
              UUID.randomUUID(),
              ExecutionExitState.STUDIO_EXITED,
              T0));
    }
    Path stored = directory.resolve(executionId + ".json");
    Path renamed = directory.resolve(UUID.randomUUID() + ".json");
    Files.move(stored, renamed);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      ExecutionExitJournalSnapshot snapshot = journal.loadAll();
      assertTrue(snapshot.records().isEmpty());
      assertSingleFailure(snapshot, ExecutionExitJournalFailure.Reason.IDENTITY_MISMATCH);
    }
    assertTrue(Files.exists(renamed));
  }

  @Test
  void operationsAfterCloseFailAndCloseIsIdempotent(@TempDir Path directory) {
    FileExecutionExitJournal journal = new FileExecutionExitJournal(directory);
    UUID executionId = UUID.randomUUID();
    journal.write(
        record(
            executionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0));
    journal.close();
    journal.close();

    assertThrows(ExecutionExitJournalException.class, journal::loadAll);
    assertThrows(ExecutionExitJournalException.class, () -> journal.delete(executionId));
    assertThrows(
        ExecutionExitJournalException.class,
        () ->
            journal.write(
                record(
                    executionId,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    ExecutionExitState.STUDIO_EXITED,
                    T0)));
  }

  @Test
  void remoteRecordRoundTripsParentAndTarget(@TempDir Path directory) {
    ExecutionExitJournalRecord record =
        ExecutionExitFixtures.journalRecord(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.REMOTE,
            UUID.randomUUID(),
            EnvironmentId.of(UUID.randomUUID()),
            ExecutionExitJournalStage.EXIT_PROOF,
            ExecutionExitState.REMOTE_ACKNOWLEDGED,
            T0);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(record);
      assertEquals(record, journal.loadAll().records().getFirst());
    }
  }

  @Test
  void corruptFieldShapeIsReportedPerFile(@TempDir Path directory) throws IOException {
    Path entry = directory.resolve(UUID.randomUUID() + ".json");
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      Files.writeString(
          entry,
          "{\"executionId\":\""
              + UUID.randomUUID()
              + "\",\"threadId\":\""
              + UUID.randomUUID()
              + "\",\"invocationId\":\""
              + UUID.randomUUID()
              + "\",\"attempt\":1,\"ownerLeaseToken\":\""
              + LEASE_ID
              + "\",\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,\"targetState\":\"STUDIO_EXITED\"}");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);

      Files.writeString(
          entry,
          "{\"executionId\":\""
              + UUID.randomUUID()
              + "\",\"threadId\":\""
              + UUID.randomUUID()
              + "\",\"invocationId\":\""
              + UUID.randomUUID()
              + "\",\"attempt\":1,\"ownerLeaseToken\":\""
              + LEASE_ID
              + "\",\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,\"targetState\":\"STUDIO_EXITED\","
              + "\"confirmedAt\":\""
              + T0
              + "\"}");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);

      Files.writeString(
          entry,
          "{\"executionId\":\""
              + UUID.randomUUID()
              + "\",\"threadId\":\""
              + UUID.randomUUID()
              + "\",\"invocationId\":\""
              + UUID.randomUUID()
              + "\",\"attempt\":1,\"ownerLeaseToken\":\""
              + LEASE_ID
              + "\",\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,\"environmentId\":null,\"targetState\":\"STUDIO_EXITED\","
              + "\"confirmedAtX\":\""
              + T0
              + "\"}");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);

      Files.writeString(
          entry,
          "{\"executionId\":\""
              + UUID.randomUUID()
              + "\",\"threadId\":\""
              + UUID.randomUUID()
              + "\",\"invocationId\":\""
              + UUID.randomUUID()
              + "\",\"attempt\":\"one\",\"ownerLeaseToken\":\""
              + LEASE_ID
              + "\",\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,\"environmentId\":null,\"targetState\":\"STUDIO_EXITED\","
              + "\"confirmedAt\":\""
              + T0
              + "\"}");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);

      Files.writeString(
          entry,
          "{\"executionId\":\""
              + UUID.randomUUID()
              + "\",\"threadId\":\""
              + UUID.randomUUID()
              + "\",\"invocationId\":\""
              + UUID.randomUUID()
              + "\",\"attempt\":1,\"ownerLeaseToken\":\"\",\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,\"environmentId\":null,\"targetState\":\"STUDIO_EXITED\","
              + "\"confirmedAt\":\""
              + T0
              + "\"}");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);
    }
  }

  @Test
  void failedProofUpgradePreservesPreparedAndCanResumeAfterStorageIsWritable(
      @TempDir Path directory) throws Exception {
    // 两阶段升级不能在写 proof 失败时丢失 PREPARED，也不能留下被误作 canonical 的临时文件。
    assumePosixNonRoot(directory);
    ExecutionExitJournalRecord proof =
        record(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    ExecutionIdentity identity =
        ExecutionExitFixtures.localIdentity(
            proof.executionId(),
            proof.identity().threadId(),
            proof.identity().invocationId(),
            proof.identity().attempt(),
            proof.identity().ownerLeaseToken(),
            proof.identity().kind());
    ExecutionExitJournalRecord prepared = ExecutionExitJournalRecord.prepared(identity);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(prepared);
      try (AutoCloseable restore = directoryPermissions(directory, "r-x------")) {
        assertThrows(ExecutionExitJournalException.class, () -> journal.write(proof));
        assertEquals(List.of(prepared), journal.loadAll().records());
        assertNoTemporaryFiles(directory);
      }
      assertEquals(proof, journal.write(proof));
      assertEquals(List.of(proof), journal.loadAll().records());
      assertNoTemporaryFiles(directory);
    }
    try (FileExecutionExitJournal reopened = new FileExecutionExitJournal(directory)) {
      assertEquals(List.of(proof), reopened.loadAll().records());
    }
  }

  @Test
  void postRenameForceFailureKeepsRecordAndRepeatsForceForExistingProof(@TempDir Path directory)
      throws Exception {
    assumePosixNonRoot(directory);
    UUID executionId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    UUID invocationId = UUID.randomUUID();
    ExecutionExitJournalRecord renamed =
        record(executionId, threadId, invocationId, ExecutionExitState.STUDIO_EXITED, T0);

    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory);
        AutoCloseable restore = directoryPermissions(directory, "-wx------")) {
      ExecutionExitJournalException first =
          assertThrows(ExecutionExitJournalException.class, () -> journal.write(renamed));
      assertTrue(first.getMessage().contains("force"));
      assertTrue(
          Files.exists(directory.resolve(executionId + ".json")),
          "atomic rename must complete before the directory force fails");

      // 已存在 canonical record 也必须重新 force；不能因为读取到旧记录就跳过持久性保证。
      ExecutionExitJournalException repeated =
          assertThrows(
              ExecutionExitJournalException.class,
              () ->
                  journal.write(
                      record(
                          executionId,
                          threadId,
                          invocationId,
                          ExecutionExitState.STUDIO_EXITED,
                          T0.plusSeconds(2))));
      assertTrue(repeated.getMessage().contains("force"));

      restore.close();
      ExecutionExitJournalRecord canonical =
          journal.write(
              record(
                  executionId,
                  threadId,
                  invocationId,
                  ExecutionExitState.STUDIO_EXITED,
                  T0.plusSeconds(3)));
      assertEquals(renamed, canonical, "the original canonical evidence and time must be reused");
      assertEquals(List.of(renamed), journal.loadAll().records());
      assertNoTemporaryFiles(directory);
    }
  }

  @Test
  void directoryWithoutWriteRejectsTemporaryCreationAndLeavesNoJsonOrTemporaryFile(
      @TempDir Path directory) throws Exception {
    assumePosixNonRoot(directory);
    UUID executionId = UUID.randomUUID();
    ExecutionExitJournalRecord record =
        record(
            executionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);

    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory);
        AutoCloseable restore = directoryPermissions(directory, "r-x------")) {
      assertThrows(ExecutionExitJournalException.class, () -> journal.write(record));
      Path target = directory.resolve(executionId + ".json");
      assertFalse(Files.exists(target));
      assertNoTemporaryFiles(directory);
      assertNoJsonFiles(directory);

      restore.close();
      assertEquals(record, journal.write(record));
      assertEquals(List.of(record), journal.loadAll().records());
    }
  }

  @Test
  void unreadableDirectoryFailsClosedAndKeepsExistingRecord(@TempDir Path directory)
      throws Exception {
    assumePosixNonRoot(directory);
    ExecutionExitJournalRecord record =
        record(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);

    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(record);
      try (AutoCloseable restore = directoryPermissions(directory, "---------")) {
        assertThrows(ExecutionExitJournalException.class, journal::loadAll);
        restore.close();
        assertEquals(
            List.of(record), journal.loadAll().records(), "the existing record must survive");
      }
    }
  }

  @Test
  void constructorFailsWithoutAcquiringChannelWhenLockFileIsNotWritable(@TempDir Path directory)
      throws Exception {
    assumePosixNonRoot(directory);
    Path lockPath = directory.resolve(".lock");
    Files.writeString(lockPath, "");

    try (AutoCloseable restore = filePermissions(lockPath, "r--------")) {
      ExecutionExitJournalException failure =
          assertThrows(
              ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(directory));
      assertTrue(failure.getMessage().contains("cannot lock"));
    }

    ExecutionExitJournalRecord record =
        record(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(record);
      assertEquals(List.of(record), journal.loadAll().records());
    }
  }

  @Test
  void crossProcessLockHolderPreventsASecondJournalProcess(@TempDir Path directory)
      throws Exception {
    try (CrossProcessLock holder = CrossProcessLock.start(directory)) {
      holder.awaitLocked();
      ExecutionExitJournalException locked =
          assertThrows(
              ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(directory));
      assertTrue(locked.getMessage().contains("already locked"));
    }

    ExecutionExitJournalRecord record =
        record(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(record);
      assertEquals(List.of(record), journal.loadAll().records());
    }
  }

  @Test
  void strictJsonParsingRejectsNonObjectDuplicateKeysAndTrailingTokens(@TempDir Path directory)
      throws IOException {
    UUID executionId = UUID.randomUUID();
    ExecutionExitJournalRecord valid =
        record(
            executionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            ExecutionExitState.STUDIO_EXITED,
            T0);
    Path entry = directory.resolve(executionId + ".json");

    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(valid);
      String template = Files.readString(entry);

      Files.writeString(entry, "[]");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);
      assertTrue(Files.exists(entry));

      Files.writeString(entry, template.replace("\"attempt\":1", "\"attempt\":1,\"attempt\":1"));
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);
      assertTrue(Files.exists(entry));

      Files.writeString(entry, template + "{}");
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);
      assertTrue(Files.exists(entry));
    }
  }

  @Test
  void unreadableRecordIsReportedWithoutBlockingHealthyRecords(@TempDir Path directory)
      throws IOException {
    Assumptions.assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
    UUID healthyId = UUID.randomUUID();
    ExecutionExitJournalRecord healthy =
        record(
            healthyId, UUID.randomUUID(), UUID.randomUUID(), ExecutionExitState.STUDIO_EXITED, T0);
    Path entry = directory.resolve(UUID.randomUUID() + ".json");
    Files.writeString(entry, "{}");
    Files.setPosixFilePermissions(entry, PosixFilePermissions.fromString("---------"));
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(healthy);
      ExecutionExitJournalSnapshot snapshot = journal.loadAll();
      assertEquals(List.of(healthy), snapshot.records());
      assertSingleFailure(snapshot, ExecutionExitJournalFailure.Reason.UNREADABLE);
    } finally {
      Files.setPosixFilePermissions(entry, PosixFilePermissions.fromString("rw-------"));
    }
  }

  private static void assertSingleFailure(
      ExecutionExitJournalSnapshot snapshot, ExecutionExitJournalFailure.Reason reason) {
    assertEquals(1, snapshot.failures().size());
    assertEquals(reason, snapshot.failures().getFirst().reason());
  }

  private static void assumePosixNonRoot(Path directory) throws IOException {
    Assumptions.assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
    Assumptions.assumeFalse(
        "root".equals(System.getProperty("user.name")),
        "root bypasses POSIX directory permission checks");
  }

  /** 设置测试目录权限，并在 TWR 关闭时恢复 0700；显式提前 close 后再次 close 仍幂等。 */
  private static AutoCloseable directoryPermissions(Path directory, String permissions)
      throws IOException {
    Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString(permissions));
    return () ->
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
  }

  /** 设置文件权限，并在 TWR 关闭时恢复 0600。 */
  private static AutoCloseable filePermissions(Path file, String permissions) throws IOException {
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
    return () -> Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
  }

  /** 真实跨进程锁持有者：子进程用同一 java.home 启动，握手完成后阻塞等待父进程关闭 stdin。 */
  private static final class CrossProcessLock implements AutoCloseable {

    private final Process process;
    private final FutureTask<String> locked;
    private final Thread reader;

    private CrossProcessLock(Process process, FutureTask<String> locked, Thread reader) {
      this.process = process;
      this.locked = locked;
      this.reader = reader;
    }

    static CrossProcessLock start(Path directory) throws IOException {
      String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
      String classpath =
          System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
      Process process =
          new ProcessBuilder(
                  java, "-cp", classpath, LockHolderProbe.class.getName(), directory.toString())
              .redirectErrorStream(true)
              .start();
      FutureTask<String> locked =
          new FutureTask<>(
              new BufferedReader(
                      new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))
                  ::readLine);
      Thread reader = new Thread(locked, "execution-exit-journal-lock-probe");
      reader.setDaemon(true);
      reader.start();
      return new CrossProcessLock(process, locked, reader);
    }

    void awaitLocked() throws Exception {
      String line = locked.get(10, TimeUnit.SECONDS);
      if (!"LOCKED".equals(line)) {
        throw new IllegalStateException("journal lock holder did not acquire the lock: " + line);
      }
    }

    @Override
    public void close() throws Exception {
      boolean interrupted = Thread.interrupted();
      Exception failure = null;

      try {
        process.getOutputStream().close();
      } catch (IOException | RuntimeException error) {
        failure = addFailure(failure, error);
      }

      boolean graceful = false;
      try {
        graceful = process.waitFor(5, TimeUnit.SECONDS);
      } catch (InterruptedException error) {
        interrupted = true;
        failure = addFailure(failure, error);
      }
      if (graceful) {
        int exitCode = process.exitValue();
        if (exitCode != 0) {
          failure =
              addFailure(
                  failure,
                  new IllegalStateException("journal lock holder exited with status " + exitCode));
        }
      } else {
        failure =
            addFailure(
                failure,
                new IllegalStateException("journal lock holder required forced termination"));
        try {
          process.destroyForcibly();
        } catch (RuntimeException error) {
          failure = addFailure(failure, error);
        }
        boolean terminated = false;
        try {
          terminated = process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
          interrupted = true;
          failure = addFailure(failure, error);
        }
        if (!terminated) {
          failure =
              addFailure(
                  failure,
                  new IllegalStateException(
                      "journal lock holder did not exit after forced termination"));
        }
      }

      try {
        process.getInputStream().close();
      } catch (IOException | RuntimeException error) {
        failure = addFailure(failure, error);
      }

      try {
        reader.join(TimeUnit.SECONDS.toMillis(5));
      } catch (InterruptedException error) {
        interrupted = true;
        failure = addFailure(failure, error);
      }
      if (reader.isAlive()) {
        locked.cancel(true);
        try {
          reader.join(TimeUnit.SECONDS.toMillis(1));
        } catch (InterruptedException error) {
          interrupted = true;
          failure = addFailure(failure, error);
        }
        if (reader.isAlive()) {
          failure =
              addFailure(
                  failure, new IllegalStateException("journal lock holder reader did not exit"));
        }
      }

      try {
        if (process.isAlive()) {
          process.destroyForcibly();
        }
      } catch (RuntimeException error) {
        failure = addFailure(failure, error);
      }

      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      if (failure != null) {
        throw failure;
      }
    }

    private static Exception addFailure(Exception primary, Exception next) {
      if (primary == null) {
        return next;
      }
      primary.addSuppressed(next);
      return primary;
    }
  }

  /** test-only 子进程入口：持有真实 journal 目录锁，直到父进程关闭 stdin。 */
  public static final class LockHolderProbe {

    private LockHolderProbe() {}

    public static void main(String[] args) throws Exception {
      try (FileExecutionExitJournal ignored = new FileExecutionExitJournal(Path.of(args[0]))) {
        System.out.println("LOCKED");
        System.out.flush();
        while (System.in.read() != -1) {
          // 父进程通过关闭 stdin 请求释放锁。
        }
      }
    }
  }

  /** test-only 子进程入口：尝试打开已被 hold 的 journal 目录，报告是否仍被锁住。 */
  public static final class LockAttemptProbe {

    private LockAttemptProbe() {}

    public static void main(String[] args) {
      try (FileExecutionExitJournal ignored = new FileExecutionExitJournal(Path.of(args[0]))) {
        System.out.println("ACQUIRED");
      } catch (ExecutionExitJournalException expected) {
        System.out.println("BLOCKED");
      }
    }
  }

  private static void assertNoTemporaryFiles(Path directory) throws IOException {
    try (var files = Files.list(directory)) {
      assertTrue(
          files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
          "no temporary file may be left behind");
    }
  }

  private static void assertNoJsonFiles(Path directory) throws IOException {
    try (var files = Files.list(directory)) {
      assertTrue(
          files.noneMatch(path -> path.getFileName().toString().endsWith(".json")),
          "no journal record may be created");
    }
  }

  @Test
  void writesFlatCanonicalJsonBytesForPreparedAndProof(@TempDir Path directory) throws IOException {
    UUID executionId = UUID.fromString("44444444-4444-4444-4444-444444444444");
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(prepared(executionId));
      assertEquals(
          "{\"executionId\":\"44444444-4444-4444-4444-444444444444\","
              + "\"threadId\":\"22222222-2222-2222-2222-222222222222\","
              + "\"turnStartEntryId\":null,"
              + "\"invocationId\":\"33333333-3333-3333-3333-333333333333\","
              + "\"attempt\":1,"
              + "\"ownerLeaseToken\":\"11111111-1111-1111-1111-111111111111\","
              + "\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,"
              + "\"environmentId\":null,"
              + "\"capability\":null,"
              + "\"stage\":\"PREPARED\","
              + "\"targetState\":null,"
              + "\"confirmedAt\":null}",
          Files.readString(directory.resolve(executionId + ".json"), StandardCharsets.UTF_8));

      journal.write(proof(executionId, ExecutionExitState.STUDIO_EXITED));
      assertEquals(
          "{\"executionId\":\"44444444-4444-4444-4444-444444444444\","
              + "\"threadId\":\"22222222-2222-2222-2222-222222222222\","
              + "\"turnStartEntryId\":null,"
              + "\"invocationId\":\"33333333-3333-3333-3333-333333333333\","
              + "\"attempt\":1,"
              + "\"ownerLeaseToken\":\"11111111-1111-1111-1111-111111111111\","
              + "\"kind\":\"TOOL\","
              + "\"parentExecutionId\":null,"
              + "\"environmentId\":null,"
              + "\"capability\":null,"
              + "\"stage\":\"EXIT_PROOF\","
              + "\"targetState\":\"STUDIO_EXITED\","
              + "\"confirmedAt\":\"2026-07-01T00:00:00.010Z\"}",
          Files.readString(directory.resolve(executionId + ".json"), StandardCharsets.UTF_8));
    }
  }

  @Test
  void preparedRecordIsDurableAndUpgradesToExitProof(@TempDir Path directory) throws IOException {
    UUID executionId = UUID.randomUUID();
    ExecutionExitJournalRecord prepared = prepared(executionId);
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      assertEquals(prepared, journal.write(prepared));
      assertEquals(List.of(prepared), journal.loadAll().records());
      assertEquals(prepared, journal.write(prepared(executionId)));

      String json = Files.readString(directory.resolve(executionId + ".json"));
      assertTrue(json.contains("\"stage\":\"PREPARED\""));
      assertTrue(json.contains("\"targetState\":null"));
      assertTrue(json.contains("\"confirmedAt\":null"));

      ExecutionExitJournalRecord proof = proof(executionId, ExecutionExitState.STUDIO_EXITED);
      assertEquals(proof, journal.write(proof));
      assertEquals(List.of(proof), journal.loadAll().records());
      assertEquals(proof, journal.write(proof));
      assertTrue(Files.readString(directory.resolve(executionId + ".json")).contains("EXIT_PROOF"));
    }
    try (FileExecutionExitJournal reopened = new FileExecutionExitJournal(directory)) {
      assertEquals(
          List.of(proof(executionId, ExecutionExitState.STUDIO_EXITED)),
          reopened.loadAll().records());
    }
  }

  @Test
  void preparedCannotRegressAfterProofAndDifferentEvidenceIsAConflict(@TempDir Path directory) {
    UUID executionId = UUID.randomUUID();
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(proof(executionId, ExecutionExitState.STUDIO_EXITED));

      ExecutionExitJournalConflictException stageConflict =
          assertThrows(
              ExecutionExitJournalConflictException.class,
              () -> journal.write(prepared(executionId)));
      assertEquals(ExecutionExitJournalConflictException.Conflict.STAGE, stageConflict.conflict());

      ExecutionExitJournalConflictException targetConflict =
          assertThrows(
              ExecutionExitJournalConflictException.class,
              () -> journal.write(proof(executionId, ExecutionExitState.NOT_STARTED)));
      assertEquals(
          ExecutionExitJournalConflictException.Conflict.TARGET, targetConflict.conflict());
    }
  }

  @Test
  void heldJournalKeepsTheDirectoryLockUntilProcessExit(@TempDir Path directory) {
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(prepared(UUID.randomUUID()));
      journal.holdUntilProcessExit();
    }
    // 仍有无法证明退出的物理执行：锁必须保留到 JVM 退出，新进程不得接管同一目录。
    assertThrows(
        ExecutionExitJournalException.class, () -> new FileExecutionExitJournal(directory));
  }

  @Test
  void heldLockSurvivesGarbageCollectionAndStillBlocksAnotherProcess(@TempDir Path directory)
      throws Exception {
    WeakReference<FileExecutionExitJournal> reference = holdCloseAndForget(directory);
    // 进程级强引用必须保留锁与通道；journal 实例本身可以被回收。
    assertTrue(retainedLockCount() >= 1, "held lock and channel must stay strongly reachable");
    for (int attempt = 0; attempt < 50 && reference.get() != null; attempt++) {
      System.gc();
      System.runFinalization();
      Thread.sleep(20);
    }
    assertEquals("BLOCKED", runLockAttemptProbe(directory));
  }

  @Test
  void holdAfterCloseThrowsInsteadOfPretendingTheLockIsHeld(@TempDir Path directory) {
    FileExecutionExitJournal journal = new FileExecutionExitJournal(directory);
    journal.close();
    assertThrows(ExecutionExitJournalException.class, journal::holdUntilProcessExit);
  }

  @Test
  void remotePreparedJournalEntryIsRejectedOnDecode(@TempDir Path directory) throws IOException {
    UUID executionId = UUID.randomUUID();
    ExecutionExitJournalRecord remote =
        ExecutionExitFixtures.journalRecord(
            executionId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.REMOTE,
            UUID.randomUUID(),
            EnvironmentId.of(UUID.randomUUID()),
            ExecutionExitJournalStage.EXIT_PROOF,
            ExecutionExitState.REMOTE_ACKNOWLEDGED,
            T0);
    Path entry = directory.resolve(executionId + ".json");
    try (FileExecutionExitJournal journal = new FileExecutionExitJournal(directory)) {
      journal.write(remote);
      String json = Files.readString(entry);
      Files.writeString(
          entry,
          json.replace("\"stage\":\"EXIT_PROOF\"", "\"stage\":\"PREPARED\"")
              .replace("\"targetState\":\"REMOTE_ACKNOWLEDGED\"", "\"targetState\":null")
              .replace("\"confirmedAt\":\"" + T0 + "\"", "\"confirmedAt\":null"));
      assertSingleFailure(journal.loadAll(), ExecutionExitJournalFailure.Reason.CORRUPT);
      assertTrue(Files.exists(entry));
    }
  }

  private static WeakReference<FileExecutionExitJournal> holdCloseAndForget(Path directory)
      throws IOException {
    FileExecutionExitJournal journal = new FileExecutionExitJournal(directory);
    try {
      journal.write(prepared(UUID.randomUUID()));
      journal.holdUntilProcessExit();
    } finally {
      journal.close();
    }
    return new WeakReference<>(journal);
  }

  private static int retainedLockCount() throws Exception {
    Field field = FileExecutionExitJournal.class.getDeclaredField("RETAINED_LOCKS");
    field.setAccessible(true);
    return ((Collection<?>) field.get(null)).size();
  }

  private static String runLockAttemptProbe(Path directory) throws Exception {
    String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    String classpath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    Process process =
        new ProcessBuilder(
                java, "-cp", classpath, LockAttemptProbe.class.getName(), directory.toString())
            .redirectErrorStream(true)
            .start();
    if (!process.waitFor(30, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new IllegalStateException("journal lock attempt probe did not exit");
    }
    String output =
        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    return output.lines().findFirst().orElse("");
  }

  private static ExecutionExitJournalRecord prepared(UUID executionId) {
    return ExecutionExitJournalRecord.prepared(identity(executionId));
  }

  private static ExecutionExitJournalRecord proof(UUID executionId, ExecutionExitState state) {
    return ExecutionExitJournalRecord.exitProof(fact(executionId), state, T0.plusMillis(10));
  }

  private static ExecutionIdentity identity(UUID executionId) {
    return ExecutionExitFixtures.localIdentity(
        executionId,
        UUID.fromString("22222222-2222-2222-2222-222222222222"),
        UUID.fromString("33333333-3333-3333-3333-333333333333"),
        1,
        LEASE_ID,
        ExecutionExitKind.TOOL);
  }

  private static ExecutionExitFact fact(UUID executionId) {
    ExecutionIdentity identity = identity(executionId);
    return ExecutionExitFixtures.fact(
        identity.executionId(),
        identity.threadId(),
        null,
        identity.invocationId(),
        identity.attempt(),
        identity.ownerLeaseToken(),
        identity.kind(),
        null,
        null,
        ExecutionExitState.UNCONFIRMED,
        T0,
        null,
        null);
  }

  private static ExecutionExitJournalRecord record(
      UUID executionId,
      UUID threadId,
      UUID invocationId,
      ExecutionExitState state,
      Instant confirmedAt) {
    return ExecutionExitFixtures.journalRecord(
        executionId,
        threadId,
        invocationId,
        1,
        LEASE_ID,
        ExecutionExitKind.TOOL,
        null,
        null,
        ExecutionExitJournalStage.EXIT_PROOF,
        state,
        confirmedAt);
  }
}
