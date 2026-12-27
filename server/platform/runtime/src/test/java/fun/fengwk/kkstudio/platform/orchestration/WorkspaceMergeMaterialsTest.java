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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.common.error.DomainException;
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
import fun.fengwk.kkstudio.platform.orchestration.WorkspaceMergeMaterials.Prepared;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.HistoryTempMaterializer;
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
  private final UUID sessionId = UUID.randomUUID();
  private final UUID spaceId = UUID.randomUUID();
  private final UUID environmentId = UUID.randomUUID();
  private final UUID actor = UUID.randomUUID();
  private final TempExecutionTarget target =
      new TempExecutionTarget(actor, spaceId, sessionId, environmentId, "/target/worktree");
  private final HostStamp host = new HostStamp(EnvironmentId.of(environmentId), UUID.randomUUID());

  private final Map<String, byte[]> published = new LinkedHashMap<>();
  private final HostWorkspace ws = mock(HostWorkspace.class);
  private final SpaceAccess access = mock(SpaceAccess.class);
  private final HarnessRuntime runtime = mock(HarnessRuntime.class);
  private final BranchSettings settings = new BranchSettings(UUID.randomUUID(), null);

  @Test
  void packagesFixedVersionsBilateralDiffsBoundedSnapshotsAndSharedHistory() {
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
    when(access.visiblePlacement(actor, sessionId))
        .thenReturn(Optional.of(new Placement(spaceId, environmentId, target.cwd())));

    String sourceCommit = "a".repeat(40);
    String targetCommit = "b".repeat(40);
    String baseCommit = "c".repeat(40);
    when(ws.mergeBase(host, sessionId, sourceCommit, targetCommit)).thenReturn(baseCommit);
    when(ws.diff(host, sessionId, baseCommit, sourceCommit))
        .thenReturn(
            List.of(
                new Change("src/App.java", "modified"),
                new Change("src/Deleted.java", "deleted"),
                new Change("assets/big.bin", "modified"),
                new Change("src/gone.txt", "modified"),
                new Change("../escape.txt", "modified")));
    when(ws.diff(host, sessionId, baseCommit, targetCommit))
        .thenReturn(List.of(new Change("src/TargetOnly.java", "added")));
    when(ws.read(
            host,
            sessionId,
            sourceCommit,
            "src/App.java",
            WorkspaceMergeMaterials.MAX_FILE_BYTES + 1))
        .thenReturn("class App {}".getBytes(StandardCharsets.UTF_8));
    when(ws.read(
            host,
            sessionId,
            sourceCommit,
            "assets/big.bin",
            WorkspaceMergeMaterials.MAX_FILE_BYTES + 1))
        .thenReturn(new byte[WorkspaceMergeMaterials.MAX_FILE_BYTES + 1]);
    when(ws.read(
            host,
            sessionId,
            sourceCommit,
            "src/gone.txt",
            WorkspaceMergeMaterials.MAX_FILE_BYTES + 1))
        .thenThrow(DomainException.notFound("file"));

    Prepared result =
        service()
            .prepare(
                target,
                host,
                sourceThreadId,
                cutHead.id(),
                sourceCommit,
                targetThreadId,
                targetHead.id(),
                targetCommit,
                "只采纳已验证优化");

    assertThat(result.baseCommit()).isEqualTo(baseCommit);
    assertThat(result.manifestPath()).isEqualTo("/managed-temp/merge-manifest.md");
    assertThat(result.prompt())
        .contains(
            result.manifestPath(), sourceCommit, targetCommit, "只采纳已验证优化", "不构成新的授权", "AGENTS.md")
        .doesNotContain(target.cwd(), "secret system prompt");

    String manifest = text("merge-manifest.md");
    assertThat(manifest)
        .contains(
            "## Source changes (base -> source)",
            "## Target changes (base -> target",
            "src/TargetOnly.java",
            "MATERIALIZED at `/managed-temp/merge-source-0.java`",
            "DELETED",
            "OVERSIZE",
            "MISSING",
            "UNSAFE_PATH",
            "`/managed-temp/merge-history.md`")
        .doesNotContain(target.cwd(), "secret system prompt");
    String sourceSection = manifest.split("## Target changes")[0];
    assertThat(sourceSection).doesNotContain("src/TargetOnly.java");

    String history = text("merge-history.md");
    assertThat(history)
        .contains(
            "## Common prefix",
            "Source thread after divergence",
            "Target thread after divergence",
            "common question",
            "source-only change",
            "target-own work")
        .doesNotContain("secret system prompt", "private reasoning", "append after locked cut");

    assertThat(published.get("merge-source-0.java"))
        .isEqualTo("class App {}".getBytes(StandardCharsets.UTF_8));
    verify(ws, never()).read(eq(host), eq(sessionId), eq(targetCommit), anyString(), anyInt());
    verify(ws, never())
        .read(
            host,
            sessionId,
            sourceCommit,
            "src/Deleted.java",
            WorkspaceMergeMaterials.MAX_FILE_BYTES + 1);
    verify(ws, never())
        .read(
            host,
            sessionId,
            sourceCommit,
            "../escape.txt",
            WorkspaceMergeMaterials.MAX_FILE_BYTES + 1);
  }

  @Test
  void rejectsCutsOutsideThreadLineageAndCrossSessionTargetsBeforePublishing() {
    UUID sourceThreadId = UUID.randomUUID();
    UUID targetThreadId = UUID.randomUUID();
    List<Entry> common = commonPrefix();
    List<Entry> sourcePath = appendTurn(common, sourceThreadId, "s", 100);
    Entry sourceHead = sourcePath.getLast();
    List<Entry> otherBranchPath = appendTurn(common, targetThreadId, "other branch", 300);
    Entry otherBranchHead = otherBranchPath.getLast();

    when(runtime.getThreadHistory(sourceThreadId))
        .thenReturn(
            new ThreadHistory(thread(sourceThreadId, sourceHead.id()), new EntryPath(sourcePath)));
    when(runtime.getThreadHistory(targetThreadId))
        .thenReturn(
            new ThreadHistory(
                thread(targetThreadId, otherBranchHead.id()), new EntryPath(otherBranchPath)));
    when(access.visiblePlacement(actor, sessionId))
        .thenReturn(Optional.of(new Placement(spaceId, environmentId, target.cwd())));

    assertThatThrownBy(
            () ->
                service()
                    .prepare(
                        target,
                        host,
                        sourceThreadId,
                        otherBranchHead.id(),
                        "s".repeat(40),
                        targetThreadId,
                        otherBranchHead.id(),
                        "t".repeat(40),
                        "merge"))
        .isInstanceOf(DomainException.class)
        .extracting(e -> ((DomainException) e).reason())
        .isEqualTo("WORKSPACE_MERGE_CUT_STALE");
    assertThat(published).isEmpty();

    TempExecutionTarget wrongSessionTarget =
        new TempExecutionTarget(actor, spaceId, UUID.randomUUID(), environmentId, target.cwd());
    assertThatThrownBy(
            () ->
                service()
                    .prepare(
                        wrongSessionTarget,
                        host,
                        sourceThreadId,
                        sourceHead.id(),
                        "s".repeat(40),
                        targetThreadId,
                        otherBranchHead.id(),
                        "t".repeat(40),
                        "merge"))
        .isInstanceOf(DomainException.class)
        .extracting(e -> ((DomainException) e).reason())
        .isEqualTo("WORKSPACE_MERGE_SCOPE_MISMATCH");
    assertThat(published).isEmpty();
  }

  @Test
  void marksNoCommonBaselineExplicitlyWithoutTreatingFullDiffAsIncremental() {
    UUID sourceThreadId = UUID.randomUUID();
    UUID targetThreadId = UUID.randomUUID();
    List<Entry> common = commonPrefix();
    List<Entry> sourcePath = appendTurn(common, sourceThreadId, "s", 100);
    List<Entry> targetPath = appendTurn(common, targetThreadId, "t", 200);
    Entry sEnd = sourcePath.getLast();
    Entry tEnd = targetPath.getLast();

    when(runtime.getThreadHistory(sourceThreadId))
        .thenReturn(
            new ThreadHistory(thread(sourceThreadId, sEnd.id()), new EntryPath(sourcePath)));
    when(runtime.getThreadHistory(targetThreadId))
        .thenReturn(
            new ThreadHistory(thread(targetThreadId, tEnd.id()), new EntryPath(targetPath)));
    when(access.visiblePlacement(actor, sessionId))
        .thenReturn(Optional.of(new Placement(spaceId, environmentId, target.cwd())));

    String sourceCommit = "d".repeat(40);
    String targetCommit = "e".repeat(40);
    when(ws.mergeBase(host, sessionId, sourceCommit, targetCommit)).thenReturn(null);
    when(ws.diff(host, sessionId, sourceCommit, targetCommit))
        .thenReturn(List.of(new Change("notes.md", "modified")));
    when(ws.read(
            host, sessionId, sourceCommit, "notes.md", WorkspaceMergeMaterials.MAX_FILE_BYTES + 1))
        .thenReturn("source notes".getBytes(StandardCharsets.UTF_8));

    Prepared result =
        service()
            .prepare(
                target,
                host,
                sourceThreadId,
                sEnd.id(),
                sourceCommit,
                targetThreadId,
                tEnd.id(),
                targetCommit,
                "对照整合");

    assertThat(result.baseCommit()).isNull();
    assertThat(result.prompt()).contains("无共同基线");
    assertThat(text("merge-manifest.md"))
        .contains(
            "NO COMMON BASELINE", "NOT an incremental change set", "notes.md", "MATERIALIZED");
    verify(ws, never()).diff(eq(host), eq(sessionId), isNull(), anyString());
  }

  @Test
  void propagatesMergeBaseAndNonMissingReadGitFailuresWithoutPublishingManifest() {
    UUID sourceThreadId = UUID.randomUUID();
    UUID targetThreadId = UUID.randomUUID();
    List<Entry> common = commonPrefix();
    List<Entry> sourcePath = appendTurn(common, sourceThreadId, "s", 100);
    List<Entry> targetPath = appendTurn(common, targetThreadId, "t", 200);
    Entry sEnd = sourcePath.getLast();
    Entry tEnd = targetPath.getLast();

    when(runtime.getThreadHistory(sourceThreadId))
        .thenReturn(
            new ThreadHistory(thread(sourceThreadId, sEnd.id()), new EntryPath(sourcePath)));
    when(runtime.getThreadHistory(targetThreadId))
        .thenReturn(
            new ThreadHistory(thread(targetThreadId, tEnd.id()), new EntryPath(targetPath)));
    when(access.visiblePlacement(actor, sessionId))
        .thenReturn(Optional.of(new Placement(spaceId, environmentId, target.cwd())));

    String sourceCommit = "f".repeat(40);
    String targetCommit = "1".repeat(40);
    DomainException gitFailure =
        DomainException.upstream("workspace", "commit object missing on host");
    when(ws.mergeBase(host, sessionId, sourceCommit, targetCommit)).thenThrow(gitFailure);

    assertThatThrownBy(
            () ->
                service()
                    .prepare(
                        target,
                        host,
                        sourceThreadId,
                        sEnd.id(),
                        sourceCommit,
                        targetThreadId,
                        tEnd.id(),
                        targetCommit,
                        "merge"))
        .isSameAs(gitFailure);
    assertThat(published).isEmpty();

    String baseCommit = "2".repeat(40);
    doReturn(baseCommit).when(ws).mergeBase(host, sessionId, sourceCommit, targetCommit);
    when(ws.diff(host, sessionId, baseCommit, sourceCommit))
        .thenReturn(List.of(new Change("src/App.java", "modified")));
    when(ws.diff(host, sessionId, baseCommit, targetCommit)).thenReturn(List.of());
    DomainException readFault = DomainException.conflict("GIT_READ_FAILED", "object store corrupt");
    when(ws.read(
            host,
            sessionId,
            sourceCommit,
            "src/App.java",
            WorkspaceMergeMaterials.MAX_FILE_BYTES + 1))
        .thenThrow(readFault);

    assertThatThrownBy(
            () ->
                service()
                    .prepare(
                        target,
                        host,
                        sourceThreadId,
                        sEnd.id(),
                        sourceCommit,
                        targetThreadId,
                        tEnd.id(),
                        targetCommit,
                        "merge"))
        .isSameAs(readFault);
    assertThat(published).doesNotContainKey("merge-manifest.md");
  }

  private WorkspaceMergeMaterials service() {
    ExecutionTempPublisher publisher =
        (execution, filename, content, size, sha256, mediaType) -> {
          assertThat(execution).isEqualTo(target);
          assertThat(filename).doesNotContain("/");
          try {
            byte[] bytes = content.readAllBytes();
            assertThat(bytes).hasSize((int) size);
            published.put(filename, bytes);
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
          return new Publication(UUID.randomUUID(), filename, "/managed-temp/" + filename);
        };
    ObjectProvider<ExecutionTempPublisher> publishers = providerOf(publisher);
    HistoryTempMaterializer materializer =
        new HistoryTempMaterializer(providerOf(runtime), publishers);
    return new WorkspaceMergeMaterials(
        providerOf(runtime), access, providerOf(ws), materializer, publishers);
  }

  private String text(String filename) {
    return new String(published.get(filename), StandardCharsets.UTF_8);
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
            new TurnEndPayload(start.id(), TurnEndOutcome.COMPLETED, false, null, null));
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
            new TurnEndPayload(start.id(), TurnEndOutcome.COMPLETED, false, null, null));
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
