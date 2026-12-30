package fun.fengwk.kkstudio.platform.interaction;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteraction;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery.EnvironmentWorkFreshness;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility.VisibleThread;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.InteractionPageDTO;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery.Approval;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery.Question;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery.Row;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/** 待办使用同一可见范围。批量解析每页候选的持久执行根和成员权限，仅为返回的条目补齐展示信息。 */
@Service
public class InteractionQueryService {

  static final int SOURCE_PAGE_SIZE = 200;
  static final int MAX_LIMIT = 100;

  private static final Comparator<InteractionCursor> ORDER =
      Comparator.comparing(InteractionCursor::createdAt).thenComparing(InteractionCursor::id);

  private final HarnessVisibility visibility;
  private final EnvironmentService environments;
  private final HarnessRuntime runtime;
  private final HarnessPlacementQuery harness;
  private final LocalPendingInteractionQuery localInteractions;

  public InteractionQueryService(
      HarnessVisibility visibility,
      EnvironmentService environments,
      HarnessRuntime runtime,
      HarnessPlacementQuery harness,
      LocalPendingInteractionQuery localInteractions) {
    this.visibility = visibility;
    this.environments = environments;
    this.runtime = runtime;
    this.harness = harness;
    this.localInteractions = localInteractions;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public InteractionPageDTO listInteractions(
      StudioPrincipal principal, @Nullable Long rootThreadId, @Nullable String cursor, int limit) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw DomainException.validation("interaction", "limit must be between 1 and " + MAX_LIMIT);
    }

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
    return new Scan(runtime, principal, rootThreadId, parseCursor(cursor), limit, null).page();
  }

  record ExecutionFilter(BiPredicate<Long, Long> builtin, BiPredicate<Long, Long> local) {}

  /** Caller supplies the execution snapshot; only actionable human interactions are listed. */
  InteractionPageDTO listForExecution(
      StudioPrincipal principal,
      Long root,
      Long space,
      @Nullable String cursor,
      ExecutionFilter canHandle) {
    requireVisiblePublicRoot(principal, root, space);
    return new Scan(runtime, principal, root, parseCursor(cursor), MAX_LIMIT, canHandle).page();
  }

  void requireVisiblePublicRoot(StudioPrincipal principal, Long root, Long space) {
    var visible = visibility.visibleThreads(principal, List.of(root)).get(root);
    if (visible == null
        || !visible.root().rootId().equals(root)
        || visible.root().kind() != ThreadKind.USER
        || !space.equals(visible.placement().spaceId())) {
      throw HarnessVisibility.notFound();
    }
  }

  private static InteractionCursor parseCursor(@Nullable String cursor) {
    try {
      return InteractionCursor.parse(cursor);
    } catch (IllegalArgumentException malformed) {
      throw DomainException.validation(
          "interaction", "cursor must be <epochMilli>:<id>", malformed);
    }
  }

  private interface LocalSource {
    List<? extends Row> page(
        Long actorId,
        @Nullable Long root,
        @Nullable Instant afterTime,
        @Nullable Long afterId,
        int limit);
  }

  private record VisibleItem(InteractionCursor key, Supplier<InteractionDTO> projection) {}

  /** Each sorted source reads after the cursor and stops at limit + 1 visible items. */
  private final class Scan {
    private final HarnessRuntime runtime;
    private final StudioPrincipal principal;
    private final @Nullable Long rootFilter;
    private final InteractionCursor after;
    private final int limit;
    private final @Nullable ExecutionFilter canHandle;
    private final ArrayList<VisibleItem> firstItems = new ArrayList<>();
    private final Map<EnvironmentId, Optional<Instant>> readyLeases = new HashMap<>();
    private final Map<EnvironmentId, String> environmentNames = new HashMap<>();

    private Scan(
        HarnessRuntime runtime,
        StudioPrincipal principal,
        @Nullable Long rootFilter,
        InteractionCursor after,
        int limit,
        @Nullable ExecutionFilter canHandle) {
      this.runtime = runtime;
      this.principal = principal;
      this.rootFilter = rootFilter;
      this.after = after;
      this.limit = limit;
      this.canHandle = canHandle;
    }

    private InteractionPageDTO page() {
      scanManual();
      scanLocal(localInteractions::questions);
      scanLocal(localInteractions::approvals);
      if (canHandle == null) {
        scanEnvironment();
      }
      firstItems.sort(Comparator.comparing(VisibleItem::key, ORDER));
      var dto = new InteractionPageDTO();
      dto.setItems(firstItems.stream().limit(limit).map(item -> item.projection().get()).toList());
      if (firstItems.size() > limit) {
        var last = firstItems.get(limit - 1).key();
        dto.setNextCursor(InteractionCursor.encode(last.createdAt(), last.id()));
      }
      if (canHandle == null) {
        dto.setFreshnessAt(freshnessAt());
      }
      return dto;
    }

    private void scanManual() {
      var current = after;
      int collected = 0;
      while (true) {
        var page =
            runtime.listPendingInteractions(current.createdAt(), current.id(), SOURCE_PAGE_SIZE);
        var rows = page.interactions();
        if (rows.isEmpty()) {
          return;
        }
        var visible =
            visibleThreads(rows.stream().map(PendingInteraction::threadId).distinct().toList());
        for (var row : rows) {
          var thread = visible.get(row.threadId());
          if (inScope(thread)
              && (canHandle == null
                  || canHandle.builtin().test(row.threadId(), row.invocationId()))) {
            var key = new InteractionCursor(row.createdAt(), row.invocationId());
            firstItems.add(new VisibleItem(key, () -> manualDto(row, thread)));
            if (++collected > limit) {
              return;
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

    private void scanLocal(LocalSource source) {
      var current = after;
      int collected = 0;
      while (true) {
        var rows =
            source.page(
                principal.userId(),
                rootFilter,
                current.createdAt(),
                current.id(),
                SOURCE_PAGE_SIZE);
        if (rows.isEmpty()) {
          return;
        }
        var visible = visibleThreads(rows.stream().map(Row::threadId).distinct().toList());
        for (var row : rows) {
          var thread = visible.get(row.threadId());
          if (inScope(thread)
              && (canHandle == null || canHandle.local().test(row.threadId(), row.controlId()))) {
            var key = new InteractionCursor(row.createdAt(), row.interactionId());
            firstItems.add(new VisibleItem(key, () -> localDto(row, thread)));
            if (++collected > limit) {
              return;
            }
          }
        }
        if (rows.size() < SOURCE_PAGE_SIZE) {
          return;
        }
        var last = rows.getLast();
        current = new InteractionCursor(last.createdAt(), last.interactionId());
      }
    }

    private void scanEnvironment() {
      var current = after;
      int collected = 0;
      while (true) {
        var page =
            runtime.listEnvironmentWaitCandidates(
                current.createdAt(), current.id(), SOURCE_PAGE_SIZE);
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
            var key =
                new InteractionCursor(
                    row.representativeCreatedAt(), row.representativeInvocationId());
            firstItems.add(new VisibleItem(key, () -> environmentDto(row, thread)));
            if (++collected > limit) {
              return;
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

    private Map<Long, VisibleThread> visibleThreads(Collection<Long> ids) {
      return visibility.visibleThreads(principal, ids);
    }

    private boolean inScope(@Nullable VisibleThread thread) {
      return thread != null && (rootFilter == null || rootFilter.equals(thread.root().rootId()));
    }

    private boolean isVisibleRoot(@Nullable VisibleThread thread, Long rootId) {
      return thread != null && rootId.equals(thread.root().rootId()) && inScope(thread);
    }

    private @Nullable Instant freshnessAt() {
      Instant earliest = null;
      EnvironmentWorkFreshness afterScope = null;
      while (true) {
        var scopes = harness.environmentWorkFreshness(rootFilter, afterScope, SOURCE_PAGE_SIZE);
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
        if (scopes.size() < SOURCE_PAGE_SIZE) {
          return earliest;
        }
        afterScope = scopes.getLast();
      }
    }

    private Optional<Instant> readyLease(EnvironmentId id) {
      return readyLeases.computeIfAbsent(id, environments::findReadyLeaseUntil);
    }

    private InteractionDTO manualDto(PendingInteraction row, VisibleThread thread) {
      String rootId = thread.root().rootId().toString();
      if (row.status() == ToolInvocationStatus.WAITING_APPROVAL) {
        int queuedSameFileCount =
            BuiltinTools.EDIT.equals(row.toolName()) || BuiltinTools.WRITE.equals(row.toolName())
                ? runtime.countQueuedSameFileMutationsAfter(row.invocationId())
                : 0;
        return new InteractionDTO.Approval(
            row.invocationId().toString(),
            row.threadId().toString(),
            row.sessionId().toString(),
            rootId,
            thread.placement().spaceId().toString(),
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
          thread.placement().spaceId().toString(),
          row.toolCallId(),
          row.toolName(),
          row.argumentsJson(),
          row.createdAt());
    }

    private InteractionDTO localDto(Row row, VisibleThread thread) {
      String rootId = thread.root().rootId().toString();
      String spaceId = thread.placement().spaceId().toString();
      return switch (row) {
        case Question question -> new InteractionDTO.LocalQuestion(
            question.interactionId().toString(),
            question.threadId().toString(),
            question.sessionId().toString(),
            rootId,
            spaceId,
            question.controlId().toString(),
            question.runId().toString(),
            question.questionId(),
            question.answerStatus(),
            question.answerRequestId(),
            question.argumentsJson(),
            question.createdAt());
        case Approval approval -> {
          var entry = approval.entry();
          yield new InteractionDTO.LocalApproval(
              approval.interactionId().toString(),
              approval.threadId().toString(),
              approval.sessionId().toString(),
              rootId,
              spaceId,
              approval.controlId().toString(),
              approval.runId().toString(),
              approval.approvalId(),
              entry.path("callId").asString(null),
              entry.required("tool").asString(),
              entry.required("argumentsJson").asString(),
              entry.required("action"),
              entry.path("truncated").asBoolean(),
              entry.path("reason").asString(null),
              entry.path("subagent").asBoolean(),
              entry.path("error").asString(null),
              approval.createdAt());
        }
      };
    }

    private InteractionDTO environmentDto(PendingEnvironmentWait row, VisibleThread thread) {
      return new InteractionDTO.EnvironmentWait(
          thread.root().rootId().toString(),
          thread.placement().spaceId().toString(),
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
