package fun.fengwk.kkstudio.platform.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Change;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.history.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Manifest;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Prepared;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Previous;
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.SourceFileMaterial;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

class WorkspaceMergeMaterialsTest {
  private static final String SOURCE_COMMIT = "a".repeat(40);
  private static final String TARGET_COMMIT = "b".repeat(40);
  private static final String BASE_COMMIT = "c".repeat(40);
  private static final String PREV_SOURCE = "1".repeat(40);
  private static final String PREV_BEFORE = "2".repeat(40);
  private static final String PREV_AFTER = "3".repeat(40);
  private static final int MAX_BYTES_READ = WorkspaceMergeMaterials.MAX_FILE_BYTES + 1;

  private final UUID sessionId = UUID.randomUUID();
  private final UUID spaceId = UUID.randomUUID();
  private final UUID environmentId = UUID.randomUUID();
  private final UUID actor = UUID.randomUUID();
  private final TempExecutionTarget target =
      new TempExecutionTarget(
          actor, spaceId, sessionId, UUID.randomUUID(), environmentId, "/target/worktree");
  private final HostStamp host = new HostStamp(EnvironmentId.of(environmentId), UUID.randomUUID());

  private final Map<String, byte[]> publishedByName = new LinkedHashMap<>();
  private final Map<String, byte[]> publishedByPath = new LinkedHashMap<>();
  private final HostWorkspace ws = mock(HostWorkspace.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final BranchSettings settings = new BranchSettings(UUID.randomUUID(), null);

  private record Heads(
      UUID sourceThreadId, UUID sourceHead, UUID targetThreadId, UUID targetHead) {}

  @Test
  void packagesStructuredJsonFixedVersionsPreviousAndBoundedSnapshots() {
    Heads heads = stubLineage();
    stubPlacement();
    String oddPath = "src/weird\nname`x`.java";
    List<Change> sourceChanges =
        List.of(
            new Change("src/App.java", "MODIFIED"),
            new Change("src/Deleted.java", "DELETED"),
            new Change("assets/big.bin", "MODIFIED"),
            new Change("src/gone.txt", "MODIFIED"),
            new Change("../escape.txt", "MODIFIED"),
            new Change(oddPath, "MODIFIED"));
    when(ws.mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT)).thenReturn(BASE_COMMIT);
    when(ws.diff(host, sessionId, BASE_COMMIT, SOURCE_COMMIT)).thenReturn(sourceChanges);
    when(ws.diff(host, sessionId, BASE_COMMIT, TARGET_COMMIT))
        .thenReturn(List.of(new Change("src/TargetOnly.java", "ADDED")));
    Previous previous = new Previous(PREV_SOURCE, PREV_BEFORE, PREV_AFTER, "PARTIAL_ADOPTED");
    when(ws.diff(host, sessionId, PREV_SOURCE, SOURCE_COMMIT))
        .thenReturn(List.of(new Change("src/AddedAfterLast.java", "ADDED")));

    when(ws.read(host, sessionId, SOURCE_COMMIT, "src/App.java", MAX_BYTES_READ))
        .thenReturn("class App {}".getBytes(StandardCharsets.UTF_8));
    when(ws.read(host, sessionId, SOURCE_COMMIT, "assets/big.bin", MAX_BYTES_READ))
        .thenThrow(DomainException.conflict("WORKSPACE_TOO_LARGE", "host file exceeds limit"));
    when(ws.read(host, sessionId, SOURCE_COMMIT, "src/gone.txt", MAX_BYTES_READ))
        .thenThrow(DomainException.notFound("file"));
    when(ws.read(host, sessionId, SOURCE_COMMIT, oddPath, MAX_BYTES_READ))
        .thenReturn("odd content".getBytes(StandardCharsets.UTF_8));

    Prepared result =
        service()
            .prepare(
                target,
                host,
                heads.sourceThreadId(),
                heads.sourceHead(),
                SOURCE_COMMIT,
                heads.targetThreadId(),
                heads.targetHead(),
                TARGET_COMMIT,
                "只采纳已验证优化",
                previous);

    assertThat(result.baseCommit()).isEqualTo(BASE_COMMIT);
    assertThat(result.manifestPath()).isEqualTo("/managed-temp/merge-manifest.json");
    assertThat(result.prompt())
        .contains(result.manifestPath(), SOURCE_COMMIT, TARGET_COMMIT, "只采纳已验证优化", "非授权", "共同基线")
        .doesNotContain(target.cwd(), "secret system prompt");
    assertThat(result.prompt().length()).isLessThan(1200);

    Manifest manifest = manifest();
    assertThat(manifest.baseCommit()).isEqualTo(BASE_COMMIT);
    assertThat(manifest.crossComparison()).isNull();
    assertThat(manifest.sourceChanges()).isEqualTo(sourceChanges);
    assertThat(manifest.targetChanges())
        .containsExactly(new Change("src/TargetOnly.java", "ADDED"));
    assertThat(manifest.sourceChanges().stream().map(Change::path))
        .doesNotContain("src/TargetOnly.java");
    assertThat(manifest.previous()).isEqualTo(previous);
    assertThat(manifest.sourceChangesSincePrevious())
        .containsExactly(new Change("src/AddedAfterLast.java", "ADDED"));
    assertThat(manifest.previousComparisonUnavailableReason()).isNull();

    Map<String, SourceFileMaterial> byRepoPath = new LinkedHashMap<>();
    for (SourceFileMaterial material : manifest.sourceSnapshots()) {
      byRepoPath.put(material.path(), material);
    }
    assertThat(byRepoPath.get("src/App.java").status()).isEqualTo("MATERIALIZED");
    assertThat(byPath(byRepoPath.get("src/App.java").materialPath()))
        .isEqualTo("class App {}".getBytes(StandardCharsets.UTF_8));
    assertThat(byRepoPath.get(oddPath).status()).isEqualTo("MATERIALIZED");
    assertThat(byPath(byRepoPath.get(oddPath).materialPath()))
        .isEqualTo("odd content".getBytes(StandardCharsets.UTF_8));
    assertThat(byRepoPath.get("assets/big.bin").status()).isEqualTo("OVERSIZE");
    assertThat(byRepoPath.get("assets/big.bin").materialPath()).isNull();
    assertThat(byRepoPath.get("src/Deleted.java").status()).isEqualTo("DELETED");
    assertThat(byRepoPath.get("src/gone.txt").status()).isEqualTo("MISSING");
    assertThat(byRepoPath.get("../escape.txt").status()).isEqualTo("UNSAFE_PATH");

    String history = new String(byPath(manifest.historyPath()), StandardCharsets.UTF_8);
    assertThat(history)
        .contains("## Common prefix", "source-only change", "target-own work")
        .doesNotContain("secret system prompt", "private reasoning", "append after locked cut");
    verify(ws, never()).read(eq(host), eq(sessionId), eq(TARGET_COMMIT), anyString(), anyInt());
    verify(ws, never()).read(host, sessionId, SOURCE_COMMIT, "src/Deleted.java", MAX_BYTES_READ);
    verify(ws, never()).read(host, sessionId, SOURCE_COMMIT, "../escape.txt", MAX_BYTES_READ);
  }

  @Test
  void noCommonBaselineComparesTargetToSourceSoSourceOnlyFilesAreNotDeletions() {
    Heads heads = stubLineage();
    stubPlacement();
    when(ws.mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT)).thenReturn(null);
    // Real git diff(target, source) reports a source-only file as added; the reverse diff would
    // call it deleted.
    when(ws.diff(host, sessionId, TARGET_COMMIT, SOURCE_COMMIT))
        .thenReturn(List.of(new Change("src/OnlyInSource.md", "ADDED")));
    when(ws.diff(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT))
        .thenReturn(List.of(new Change("src/OnlyInSource.md", "DELETED")));
    when(ws.read(host, sessionId, SOURCE_COMMIT, "src/OnlyInSource.md", MAX_BYTES_READ))
        .thenReturn("only in source".getBytes(StandardCharsets.UTF_8));

    Prepared result =
        service()
            .prepare(
                target,
                host,
                heads.sourceThreadId(),
                heads.sourceHead(),
                SOURCE_COMMIT,
                heads.targetThreadId(),
                heads.targetHead(),
                TARGET_COMMIT,
                "整合",
                null);

    assertThat(result.baseCommit()).isNull();
    assertThat(result.prompt()).contains("无共同基线");
    Manifest manifest = manifest();
    assertThat(manifest.crossComparison()).isNotNull();
    assertThat(manifest.crossComparison().fromCommit()).isEqualTo(TARGET_COMMIT);
    assertThat(manifest.crossComparison().toCommit()).isEqualTo(SOURCE_COMMIT);
    assertThat(manifest.crossComparison().incremental()).isFalse();
    assertThat(manifest.crossComparison().changes())
        .containsExactly(new Change("src/OnlyInSource.md", "ADDED"));
    assertThat(manifest.sourceChanges()).isEmpty();
    assertThat(manifest.targetChanges()).isEmpty();
    assertThat(manifest.previous()).isNull();
    assertThat(manifest.notes()).anyMatch(note -> note.contains("No common baseline"));
    assertThat(manifest.sourceSnapshots())
        .singleElement()
        .extracting(SourceFileMaterial::status)
        .isEqualTo("MATERIALIZED");
    verify(ws, never()).diff(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT);
    verify(ws, never()).diff(eq(host), eq(sessionId), isNull(), anyString());
  }

  @Test
  void candidateAttemptLimitBoundsOversizeAndMissingReadsRatherThanOnlySuccesses() {
    Heads heads = stubLineage();
    stubPlacement();
    List<Change> many = new ArrayList<>();
    for (int i = 0; i < WorkspaceMergeMaterials.MAX_FILE_ATTEMPTS + 5; i++) {
      many.add(new Change(String.format("src/file-%03d.java", i), "MODIFIED"));
    }
    when(ws.mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT)).thenReturn(BASE_COMMIT);
    when(ws.diff(host, sessionId, BASE_COMMIT, SOURCE_COMMIT)).thenReturn(many);
    when(ws.diff(host, sessionId, BASE_COMMIT, TARGET_COMMIT)).thenReturn(List.of());
    when(ws.read(eq(host), eq(sessionId), eq(SOURCE_COMMIT), anyString(), eq(MAX_BYTES_READ)))
        .thenThrow(DomainException.conflict("WORKSPACE_TOO_LARGE", "too large"));

    service()
        .prepare(
            target,
            host,
            heads.sourceThreadId(),
            heads.sourceHead(),
            SOURCE_COMMIT,
            heads.targetThreadId(),
            heads.targetHead(),
            TARGET_COMMIT,
            "merge",
            null);

    verify(ws, times(WorkspaceMergeMaterials.MAX_FILE_ATTEMPTS))
        .read(eq(host), eq(sessionId), eq(SOURCE_COMMIT), anyString(), eq(MAX_BYTES_READ));
    Manifest manifest = manifest();
    assertThat(manifest.sourceSnapshots()).hasSize(many.size());
    assertThat(manifest.sourceSnapshots().subList(0, WorkspaceMergeMaterials.MAX_FILE_ATTEMPTS))
        .allMatch(s -> s.status().equals("OVERSIZE"));
    assertThat(
            manifest
                .sourceSnapshots()
                .subList(WorkspaceMergeMaterials.MAX_FILE_ATTEMPTS, many.size()))
        .allMatch(s -> s.status().equals("LIMIT_EXCEEDED"));
    verify(ws, never())
        .read(
            host,
            sessionId,
            SOURCE_COMMIT,
            String.format("src/file-%03d.java", WorkspaceMergeMaterials.MAX_FILE_ATTEMPTS),
            MAX_BYTES_READ);
  }

  @Test
  void previousMissingReferenceDegradesOnlyThatComparisonAndKeepsFullMaterials() {
    Heads heads = stubLineage();
    stubPlacement();
    when(ws.mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT)).thenReturn(BASE_COMMIT);
    when(ws.diff(host, sessionId, BASE_COMMIT, SOURCE_COMMIT))
        .thenReturn(List.of(new Change("src/App.java", "MODIFIED")));
    when(ws.diff(host, sessionId, BASE_COMMIT, TARGET_COMMIT))
        .thenReturn(List.of(new Change("src/Target.java", "MODIFIED")));
    when(ws.read(host, sessionId, SOURCE_COMMIT, "src/App.java", MAX_BYTES_READ))
        .thenReturn("app".getBytes(StandardCharsets.UTF_8));
    when(ws.diff(host, sessionId, PREV_SOURCE, SOURCE_COMMIT))
        .thenThrow(
            DomainException.conflict("WORKSPACE_COMMIT_UNAVAILABLE", "previous commit missing"));

    Previous previous = new Previous(PREV_SOURCE, PREV_BEFORE, null, "STOPPED");
    service()
        .prepare(
            target,
            host,
            heads.sourceThreadId(),
            heads.sourceHead(),
            SOURCE_COMMIT,
            heads.targetThreadId(),
            heads.targetHead(),
            TARGET_COMMIT,
            "merge",
            previous);

    Manifest manifest = manifest();
    assertThat(manifest.previous()).isEqualTo(previous);
    assertThat(manifest.sourceChangesSincePrevious()).isNull();
    assertThat(manifest.previousComparisonUnavailableReason()).isNotBlank();
    assertThat(manifest.sourceChanges()).containsExactly(new Change("src/App.java", "MODIFIED"));
    assertThat(manifest.targetChanges()).containsExactly(new Change("src/Target.java", "MODIFIED"));
    assertThat(manifest.sourceSnapshots()).hasSize(1);
    assertThat(manifest.historyPath()).isNotBlank();
  }

  @Test
  void propagatesMergeBaseReadAndPreviousNonMissingGitFailuresWithoutSwallowing() {
    Heads heads = stubLineage();
    stubPlacement();
    DomainException mergeFault =
        DomainException.upstream("workspace", "commit object missing on host");
    when(ws.mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT)).thenThrow(mergeFault);

    assertThatThrownBy(() -> prepareDefault(heads, null)).isSameAs(mergeFault);
    assertThat(publishedByName).isEmpty();

    doReturn(BASE_COMMIT).when(ws).mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT);
    when(ws.diff(host, sessionId, BASE_COMMIT, SOURCE_COMMIT))
        .thenReturn(List.of(new Change("src/App.java", "MODIFIED")));
    when(ws.diff(host, sessionId, BASE_COMMIT, TARGET_COMMIT)).thenReturn(List.of());
    DomainException otherReason =
        DomainException.conflict("WORKSPACE_BUSY", "workspace is busy, not too large");
    when(ws.read(host, sessionId, SOURCE_COMMIT, "src/App.java", MAX_BYTES_READ))
        .thenThrow(otherReason);
    assertThatThrownBy(() -> prepareDefault(heads, null)).isSameAs(otherReason);
    assertThat(publishedByName).isEmpty();

    doReturn("ok".getBytes(StandardCharsets.UTF_8))
        .when(ws)
        .read(host, sessionId, SOURCE_COMMIT, "src/App.java", MAX_BYTES_READ);
    DomainException previousFault = DomainException.conflict("GIT_DIFF_FAILED", "corrupt object");
    when(ws.diff(host, sessionId, PREV_SOURCE, SOURCE_COMMIT)).thenThrow(previousFault);
    assertThatThrownBy(
            () ->
                prepareDefault(
                    heads, new Previous(PREV_SOURCE, PREV_BEFORE, PREV_AFTER, "COMPLETED")))
        .isSameAs(previousFault);
    assertThat(publishedByName).doesNotContainKey(WorkspaceMergeMaterials.MANIFEST_FILENAME);
  }

  @Test
  void rejectsInvalidCommitHexInvalidBaseCommitAndCutOutsideLineage() {
    Heads heads = stubLineage();
    stubPlacement();

    for (String bad : List.of("A".repeat(40), "s".repeat(40), "a".repeat(39), "a".repeat(65))) {
      assertThatThrownBy(
              () ->
                  service()
                      .prepare(
                          target,
                          host,
                          heads.sourceThreadId(),
                          heads.sourceHead(),
                          bad,
                          heads.targetThreadId(),
                          heads.targetHead(),
                          TARGET_COMMIT,
                          "merge",
                          null))
          .isInstanceOf(DomainException.class);
    }
    assertThatThrownBy(
            () ->
                service()
                    .prepare(
                        target,
                        host,
                        heads.sourceThreadId(),
                        heads.sourceHead(),
                        SOURCE_COMMIT,
                        heads.targetThreadId(),
                        heads.targetHead(),
                        TARGET_COMMIT,
                        "merge",
                        new Previous(PREV_SOURCE, "bad", null, "OK")))
        .isInstanceOf(DomainException.class);

    // Invalid non-null merge base from host fails explicitly instead of being treated as valid or
    // null.
    when(ws.mergeBase(host, sessionId, SOURCE_COMMIT, TARGET_COMMIT)).thenReturn("not-a-commit");
    assertThatThrownBy(() -> prepareDefault(heads, null))
        .isInstanceOf(DomainException.class)
        .extracting(e -> ((DomainException) e).code())
        .isEqualTo(DomainErrorCode.UPSTREAM_FAILED);
    assertThat(publishedByName).isEmpty();
  }

  @Test
  void rejectsNonRootUserThreadsAndCutsOutsideThreadLineageBeforePublishing() {
    Heads heads = stubLineage();
    stubPlacement();

    assertThatThrownBy(
            () ->
                service()
                    .prepare(
                        target,
                        host,
                        heads.sourceThreadId(),
                        heads.targetHead(),
                        SOURCE_COMMIT,
                        heads.targetThreadId(),
                        heads.targetHead(),
                        TARGET_COMMIT,
                        "merge",
                        null))
        .isInstanceOf(DomainException.class)
        .extracting(e -> ((DomainException) e).reason())
        .isEqualTo("WORKSPACE_MERGE_CUT_STALE");

    ThreadState fakeNonRoot = mock(ThreadState.class);
    List<Entry> sourcePath = sourceEntries.get(heads.sourceThreadId());
    when(fakeNonRoot.kind()).thenReturn(ThreadKind.USER);
    when(fakeNonRoot.parentThreadId()).thenReturn(null);
    when(fakeNonRoot.rootThreadId()).thenReturn(UUID.randomUUID());
    when(fakeNonRoot.id()).thenReturn(heads.sourceThreadId());
    when(fakeNonRoot.sessionId()).thenReturn(sessionId);
    when(fakeNonRoot.headEntryId()).thenReturn(sourcePath.get(sourcePath.size() - 1).id());
    ThreadHistory nonRootHistory = new ThreadHistory(fakeNonRoot, new EntryPath(sourcePath));
    doReturn(nonRootHistory).when(runtime).getThreadHistory(heads.sourceThreadId());

    assertThatThrownBy(() -> prepareDefault(heads, null))
        .isInstanceOf(DomainException.class)
        .extracting(e -> ((DomainException) e).reason())
        .isEqualTo("WORKSPACE_MERGE_SCOPE_MISMATCH");
    assertThat(publishedByName).isEmpty();
  }

  private final Map<UUID, List<Entry>> sourceEntries = new LinkedHashMap<>();

  private Prepared prepareDefault(Heads heads, Previous previous) {
    return service()
        .prepare(
            target,
            host,
            heads.sourceThreadId(),
            heads.sourceHead(),
            SOURCE_COMMIT,
            heads.targetThreadId(),
            heads.targetHead(),
            TARGET_COMMIT,
            "merge",
            previous);
  }

  private Heads stubLineage() {
    UUID sourceThreadId = UUID.randomUUID();
    UUID targetThreadId = UUID.randomUUID();
    List<Entry> common = commonPrefix();
    List<Entry> sourceCut = appendTurn(common, sourceThreadId, "source-only change", 100);
    Entry cutHead = sourceCut.getLast();
    List<Entry> sourceFull = appendTurn(sourceCut, sourceThreadId, "append after locked cut", 200);
    List<Entry> targetPath = appendTurn(common, targetThreadId, "target-own work", 300);
    Entry targetHead = targetPath.getLast();

    when(runtime.getThreadHistory(sourceThreadId))
        .thenReturn(
            new ThreadHistory(
                thread(sourceThreadId, sourceFull.getLast().id()), new EntryPath(sourceFull)));
    when(runtime.getThreadHistory(targetThreadId))
        .thenReturn(
            new ThreadHistory(thread(targetThreadId, targetHead.id()), new EntryPath(targetPath)));
    sourceEntries.put(sourceThreadId, sourceFull);
    return new Heads(sourceThreadId, cutHead.id(), targetThreadId, targetHead.id());
  }

  private void stubPlacement() {
    when(access.visiblePlacement(actor, sessionId))
        .thenReturn(Optional.of(new Placement(spaceId, environmentId, target.cwd())));
  }

  private Manifest manifest() {
    byte[] bytes = publishedByName.get(WorkspaceMergeMaterials.MANIFEST_FILENAME);
    assertThat(bytes).isNotNull();
    return StrictJson.standard()
        .read(new String(bytes, StandardCharsets.UTF_8), Manifest.class, "testManifest");
  }

  private byte[] byPath(String publicationPath) {
    return publishedByPath.get(publicationPath);
  }

  private WorkspaceMergeMaterials service() {
    ExecutionTempPublisher publisher =
        (execution, filename, content, size, sha256, mediaType) -> {
          assertThat(execution).isEqualTo(target);
          assertThat(filename).doesNotContain("/");
          try {
            byte[] bytes = content.readAllBytes();
            assertThat(bytes).hasSize((int) size);
            publishedByName.put(filename, bytes);
            Publication publication =
                new Publication(UUID.randomUUID(), filename, "/managed-temp/" + filename);
            publishedByPath.put(publication.path(), bytes);
            return publication;
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        };
    ObjectProvider<ExecutionTempPublisher> publishers = providerOf(publisher);
    HistoryTempMaterializer materializer =
        new HistoryTempMaterializer(providerOf(runtime), publishers);
    return new WorkspaceMergeMaterials(
        providerOf(runtime), access, providerOf(ws), materializer, publishers);
  }

  private List<Entry> commonPrefix() {
    Entry root = new Entry(newId(1), sessionId, null, new RootPayload(settings), Instant.EPOCH);
    Entry system =
        entry(
            11,
            root.id(),
            new SystemPayload(
                Map.of("1-role", "secret system prompt"), List.of(), List.of(), true));
    Entry start =
        entry(
            12,
            system.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, UUID.randomUUID()));
    Entry user =
        entry(13, start.id(), new MessagePayload(AgentMessage.user("common question"), null, null));
    Entry assistant =
        entry(
            14,
            user.id(),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT,
                    List.of(
                        new ThinkingMessageContent("private reasoning"),
                        new TextMessageContent("common answer"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null));
    Entry end =
        entry(
            15,
            assistant.id(),
            new TurnEndPayload(start.id(), TurnEndOutcome.COMPLETED, false, null));
    return List.of(root, system, start, user, assistant, end);
  }

  private List<Entry> appendTurn(List<Entry> base, UUID threadId, String text, int seed) {
    Entry parent = base.get(base.size() - 1);
    Entry start =
        entry(seed, parent.id(), new TurnStartPayload(TurnStartReason.INPUT, settings, threadId));
    Entry user =
        entry(seed + 1, start.id(), new MessagePayload(AgentMessage.user(text), null, null));
    Entry assistant =
        entry(
            seed + 2,
            user.id(),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text + " done"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null));
    Entry end =
        entry(
            seed + 3,
            assistant.id(),
            new TurnEndPayload(start.id(), TurnEndOutcome.COMPLETED, false, null));
    List<Entry> result = new ArrayList<>(base);
    result.add(start);
    result.add(user);
    result.add(assistant);
    result.add(end);
    return List.copyOf(result);
  }

  private Entry entry(int n, UUID parentId, EntryPayload payload) {
    return new Entry(newId(n), sessionId, parentId, payload, Instant.EPOCH);
  }

  private static UUID newId(int n) {
    return new UUID(0L, 10_000L + n);
  }

  private ThreadState thread(UUID threadId, UUID headEntryId) {
    return new ThreadState(
        threadId,
        sessionId,
        null,
        headEntryId,
        "0".repeat(64),
        "thread-" + threadId,
        threadId,
        null,
        ThreadKind.USER,
        null,
        ThreadExecutionControl.RUNNABLE,
        0,
        1,
        0,
        Instant.EPOCH,
        Instant.EPOCH);
  }

  @SuppressWarnings("unchecked")
  private static <T> ObjectProvider<T> providerOf(T value) {
    ObjectProvider<T> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(value);
    return provider;
  }
}
