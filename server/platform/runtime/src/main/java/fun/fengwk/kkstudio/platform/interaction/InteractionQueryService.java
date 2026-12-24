package fun.fengwk.kkstudio.platform.interaction;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.EnvironmentWorkFreshness;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility.VisibleThread;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionSourceDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingQuestionQuery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** 待办与 total 使用同一可见范围。批量解析每页候选的持久执行根和成员权限，仅为返回的条目补齐展示信息。 */
@Service
public class InteractionQueryService {

  static final int COUNT_PAGE_SIZE = 200;
  static final int MAX_LIMIT = 100;

  private static final Comparator<InteractionCursor> ORDER =
      Comparator.comparing(InteractionCursor::createdAt)
          .thenComparing(InteractionCursor::id, UuidOrder.COMPARATOR);

  private final HarnessVisibility visibility;
  private final EnvironmentService environments;
  private final InteractionRootResolver rootResolver;
  private final HarnessPlacementQuery harness;
  private final LocalPendingQuestionQuery localQuestions;

  public InteractionQueryService(
      HarnessVisibility visibility,
      EnvironmentService environments,
      ObjectProvider<HarnessRuntime> runtimes,
      HarnessPlacementQuery harness,
      LocalPendingQuestionQuery localQuestions) {
    this.visibility = visibility;
    this.environments = environments;
    this.rootResolver = new InteractionRootResolver(runtimes);
    this.harness = harness;
    this.localQuestions = localQuestions;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public InteractionPageDTO listInteractions(
      StudioPrincipal principal, @Nullable UUID rootThreadId, @Nullable String cursor, int limit) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw DomainException.validation("interaction", "limit must be between 1 and " + MAX_LIMIT);
    }
    HarnessRuntime runtime = rootResolver.requireRuntime();
    if (rootThreadId != null) {
      var visible = visibility.visibleThreads(principal, List.of(rootThreadId)).get(rootThreadId);
      if (visible == null) {
        throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
      }
      if (!visible.root().rootId().equals(rootThreadId)) {
        throw DomainException.validation(
            "interaction", "rootThreadId must be an execution root: " + rootThreadId);
      }
    }
    return new Scan(runtime, principal, rootThreadId, parseCursor(cursor), limit).page();
  }

  private static InteractionCursor parseCursor(@Nullable String cursor) {
    try {
      return InteractionCursor.parse(cursor);
    } catch (IllegalArgumentException malformed) {
      throw DomainException.validation(
          "interaction", "cursor must be <epochMilli>:<uuid>", malformed);
    }
  }

  private record VisibleItem(InteractionCursor key, Supplier<InteractionDTO> projection) {}

  /**
   * Each sorted source keeps at most limit + 1 visible items after the cursor while counting its
   * full scope.
   */
  private final class Scan {
    private final HarnessRuntime runtime;
    private final StudioPrincipal principal;
    private final @Nullable UUID rootFilter;
    private final InteractionCursor after;
    private final int limit;
    private final ArrayList<VisibleItem> firstItems = new ArrayList<>();
    private final Map<EnvironmentId, Optional<Instant>> readyLeases = new HashMap<>();
    private final Map<UUID, InteractionSourceDTO> sources = new HashMap<>();
    private final Map<EnvironmentId, String> environmentNames = new HashMap<>();
    private int total;

    private Scan(
        HarnessRuntime runtime,
        StudioPrincipal principal,
        @Nullable UUID rootFilter,
        InteractionCursor after,
        int limit) {
      this.runtime = runtime;
      this.principal = principal;
      this.rootFilter = rootFilter;
      this.after = after;
      this.limit = limit;
    }

    private InteractionPageDTO page() {
      scanManual();
      scanLocal();
      scanEnvironment();
      firstItems.sort(Comparator.comparing(VisibleItem::key, ORDER));
      var dto = new InteractionPageDTO();
      dto.setItems(firstItems.stream().limit(limit).map(item -> item.projection().get()).toList());
      if (firstItems.size() > limit) {
        var last = firstItems.get(limit - 1).key();
        dto.setNextCursor(InteractionCursor.encode(last.createdAt(), last.id()));
      }
      dto.setTotal(total);
      dto.setFreshnessAt(freshnessAt());
      return dto;
    }

    private void scanManual() {
      var current = InteractionCursor.start();
      int streamStart = firstItems.size();
      while (true) {
        var page =
            runtime.listPendingInteractions(current.createdAt(), current.id(), COUNT_PAGE_SIZE);
        var rows = page.interactions();
        if (rows.isEmpty()) {
          return;
        }
        var visible =
            visibleThreads(rows.stream().map(PendingInteraction::threadId).distinct().toList());
        for (var row : rows) {
          var thread = visible.get(row.threadId());
          if (inScope(thread)) {
            total++;
            var key = new InteractionCursor(row.createdAt(), row.invocationId());
            if (include(key, streamStart)) {
              firstItems.add(new VisibleItem(key, () -> manualDto(row, thread)));
            }
          }
        }
        if (!page.hasMore()) {
          return;
        }
        var last = rows.getLast();
        current = new InteractionCursor(last.createdAt(), last.invocationId());
      }
    }

    private void scanLocal() {
      var current = InteractionCursor.start();
      int streamStart = firstItems.size();
      while (true) {
        var rows =
            localQuestions.page(
                principal.userId(), rootFilter, current.createdAt(), current.id(), COUNT_PAGE_SIZE);
        if (rows.isEmpty()) {
          return;
        }
        var visible =
            visibleThreads(
                rows.stream().map(LocalPendingQuestionQuery.Row::threadId).distinct().toList());
        for (var row : rows) {
          var thread = visible.get(row.threadId());
          if (inScope(thread)) {
            total++;
            var key = new InteractionCursor(row.createdAt(), row.interactionId());
            if (include(key, streamStart)) {
              firstItems.add(
                  new VisibleItem(
                      key,
                      () ->
                          new InteractionDTO.LocalQuestion(
                              row.interactionId().toString(),
                              row.threadId().toString(),
                              row.sessionId().toString(),
                              thread.root().rootId().toString(),
                              source(thread),
                              row.turnId().toString(),
                              row.runId().toString(),
                              row.questionId(),
                              row.answerStatus(),
                              row.answerRequestId(),
                              row.argumentsJson(),
                              row.createdAt())));
            }
          }
        }
        if (rows.size() < COUNT_PAGE_SIZE) {
          return;
        }
        var last = rows.getLast();
        current = new InteractionCursor(last.createdAt(), last.interactionId());
      }
    }

    private void scanEnvironment() {
      var current = InteractionCursor.start();
      int streamStart = firstItems.size();
      while (true) {
        var page =
            runtime.listEnvironmentWaitCandidates(
                current.createdAt(), current.id(), COUNT_PAGE_SIZE);
        var rows = page.waits();
        if (rows.isEmpty()) {
          return;
        }
        var visible =
            visibleThreads(
                rows.stream().map(PendingEnvironmentWait::rootThreadId).distinct().toList());
        for (var row : rows) {
          var thread = visible.get(row.rootThreadId());
          if (isVisibleRoot(thread, row.rootThreadId())
              && readyLease(row.environmentId()).isEmpty()) {
            total++;
            var key =
                new InteractionCursor(
                    row.representativeCreatedAt(), row.representativeInvocationId());
            if (include(key, streamStart)) {
              firstItems.add(new VisibleItem(key, () -> environmentDto(row, thread)));
            }
          }
        }
        if (!page.hasMore()) {
          return;
        }
        var last = rows.getLast();
        current =
            new InteractionCursor(
                last.representativeCreatedAt(), last.representativeInvocationId());
      }
    }

    private boolean include(InteractionCursor key, int streamStart) {
      return firstItems.size() - streamStart <= limit && ORDER.compare(key, after) > 0;
    }

    private Map<UUID, VisibleThread> visibleThreads(Collection<UUID> ids) {
      return visibility.visibleThreads(principal, ids);
    }

    private boolean inScope(@Nullable VisibleThread thread) {
      return thread != null && (rootFilter == null || rootFilter.equals(thread.root().rootId()));
    }

    private boolean isVisibleRoot(@Nullable VisibleThread thread, UUID rootId) {
      return thread != null && rootId.equals(thread.root().rootId()) && inScope(thread);
    }

    private @Nullable Instant freshnessAt() {
      Instant earliest = null;
      EnvironmentWorkFreshness afterScope = null;
      while (true) {
        var scopes = harness.environmentWorkFreshness(rootFilter, afterScope, COUNT_PAGE_SIZE);
        if (scopes.isEmpty()) {
          return earliest;
        }
        var visible =
            visibleThreads(
                scopes.stream().map(EnvironmentWorkFreshness::rootId).distinct().toList());
        for (var scope : scopes) {
          if (isVisibleRoot(visible.get(scope.rootId()), scope.rootId())) {
            earliest = earlier(earliest, scope.workChangeAt());
            earliest =
                earlier(earliest, readyLease(EnvironmentId.of(scope.environmentId())).orElse(null));
          }
        }
        if (scopes.size() < COUNT_PAGE_SIZE) {
          return earliest;
        }
        afterScope = scopes.getLast();
      }
    }

    private Optional<Instant> readyLease(EnvironmentId id) {
      return readyLeases.computeIfAbsent(id, environments::findReadyLeaseUntil);
    }

    private InteractionSourceDTO source(VisibleThread thread) {
      return sources.computeIfAbsent(
          thread.root().rootId(),
          rootId -> {
            var source = new InteractionSourceDTO();
            var placement = thread.placement();
            source.setKind("CHAT_SPACE");
            source.setId(placement.spaceId().toString());
            source.setTitle("Chat space");
            source.setLink("/spaces/" + placement.spaceId());
            return source;
          });
    }

    private InteractionDTO manualDto(PendingInteraction row, VisibleThread thread) {
      String rootId = thread.root().rootId().toString();
      if (row.status() == ToolInvocationStatus.WAITING_APPROVAL) {
        int queuedSameFileCount =
            "edit".equals(row.toolName()) || "write".equals(row.toolName())
                ? runtime.countQueuedSameFileMutationsAfter(row.invocationId())
                : 0;
        return new InteractionDTO.Approval(
            row.invocationId().toString(),
            row.threadId().toString(),
            row.sessionId().toString(),
            rootId,
            source(thread),
            row.toolCallId(),
            row.toolName(),
            row.argumentsJson(),
            JsonValues.readTree(row.approvalJson()),
            queuedSameFileCount,
            row.createdAt());
      }
      return new InteractionDTO.Input(
          row.invocationId().toString(),
          row.threadId().toString(),
          row.sessionId().toString(),
          rootId,
          source(thread),
          row.toolCallId(),
          row.toolName(),
          row.argumentsJson(),
          row.createdAt());
    }

    private InteractionDTO environmentDto(PendingEnvironmentWait row, VisibleThread thread) {
      return new InteractionDTO.EnvironmentWait(
          thread.root().rootId().toString(),
          source(thread),
          row.environmentId().value().toString(),
          environmentNames.computeIfAbsent(row.environmentId(), environments::requireName),
          row.waitingCount(),
          row.representativeCreatedAt());
    }
  }

  private static @Nullable Instant earlier(@Nullable Instant first, @Nullable Instant second) {
    return first == null || (second != null && second.isBefore(first)) ? second : first;
  }
}
