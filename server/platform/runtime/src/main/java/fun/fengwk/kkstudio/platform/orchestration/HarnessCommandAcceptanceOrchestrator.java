package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptService;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Harness 命令接受与用户消息内容物化的事务边界。
 *
 * <p>创建与既有 Thread 写入分别由调用方选择入口；Runtime 接受和附件物化在同一物理事务内完成。
 */
@Service
public class HarnessCommandAcceptanceOrchestrator {

  private final StorageFileGrants grants;
  private final HarnessRuntime runtime;
  private final TempUploadReceiptService tempReceipts;
  private final HarnessPlacementQuery placements;
  private final ObjectProvider<ThreadWorkspaces> threadWorkspaces;
  private final SessionBlobRefManager refManager;
  private final StorageBlobManager blobManager;
  private final UserMessageContentPreparer contentPreparer;

  public HarnessCommandAcceptanceOrchestrator(
      HarnessRuntime runtime,
      StorageUploadService uploadService,
      SessionBlobRefManager refManager,
      StorageBlobManager blobManager,
      SystemSettingsSnapshot settingsSnapshot,
      TempUploadReceiptService tempReceipts,
      HarnessPlacementQuery placements,
      ObjectProvider<ThreadWorkspaces> threadWorkspaces,
      StorageFileGrants grants) {
    this.grants = grants;
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.tempReceipts = tempReceipts;
    this.placements = placements;
    this.threadWorkspaces = threadWorkspaces;
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.blobManager = Objects.requireNonNull(blobManager, "blobManager");
    this.contentPreparer =
        new UserMessageContentPreparer(
            this.refManager,
            blobManager,
            uploadService,
            () -> settingsSnapshot.get().storageMedia().imageTier(),
            () -> settingsSnapshot.get().storageMedia().maxImagesPerRequest(),
            grants);
  }

  /** Joins the product transaction; placement is inserted through the hook under pre-held locks. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<TurnReceipt> createSession(
      Long sessionId,
      Long threadId,
      String name,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<Long> insertPlacement,
      Integer protocolMaxImages) {
    return createSession(
        sessionId,
        threadId,
        name,
        initialSettings,
        firstTurn,
        insertPlacement,
        protocolMaxImages,
        null);
  }

  /** Consumes creation-bound Temp receipts under the caller's locked space placement. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<TurnReceipt> createSession(
      Long sessionId,
      Long threadId,
      String name,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<Long> insertPlacement,
      Integer protocolMaxImages,
      Long spaceId) {
    Binding binding = null;
    if (spaceId != null && firstTurn != null && firstTurn.placement() != null) {
      var placement = firstTurn.placement();
      binding =
          new Binding(
              firstTurn.actorId(),
              spaceId,
              null,
              null,
              TempRelayAuthorization.creationKeyHash(
                  firstTurn.actorId(), spaceId, firstTurn.idempotencyKey()),
              placement.environmentId(),
              placement.cwd());
    }
    final Binding openingBinding = binding;
    return runtime.createSession(
        sessionId,
        threadId,
        name,
        initialSettings,
        firstTurn,
        insertPlacement,
        firstTurn == null
            ? AcceptancePreflight.IDENTITY
            : preflight(
                firstTurn.actorId(), threadId, ignored -> openingBinding, protocolMaxImages));
  }

  /** Joins the product transaction and copies only visible history into the new session. */
  @Transactional(propagation = Propagation.MANDATORY)
  public ThreadState createForkedSession(
      Long sessionId,
      Long threadId,
      String name,
      Long sourceSessionId,
      Long sourceThreadId,
      Long turnEndEntryId,
      Consumer<Long> insertPlacement) {

    runtime
        .findThreadState(sourceThreadId)
        .filter(source -> sourceSessionId.equals(source.sessionId()))
        .orElseThrow(() -> DomainException.notFound("thread"));
    return runtime.createForkedSession(
        sessionId,
        threadId,
        name,
        sourceThreadId,
        turnEndEntryId,
        insertPlacement,
        (target, entries) ->
            SessionEntryResources.retainCopied(blobManager, refManager, grants, target, entries));
  }

  /** Joins the product transaction; the caller has already authorized the source and assets. */
  @Transactional(propagation = Propagation.MANDATORY)
  public TurnReceipt createExecutionBranch(
      Long sourceThreadId,
      Long expectedHeadEntryId,
      Long turnEndEntryId,
      Long threadId,
      String name,
      OpeningTurn firstTurn,
      Integer protocolMaxImages) {
    return createExecutionBranch(
        sourceThreadId,
        expectedHeadEntryId,
        turnEndEntryId,
        threadId,
        name,
        firstTurn,
        protocolMaxImages,
        null);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public TurnReceipt createExecutionBranch(
      Long sourceThreadId,
      Long expectedHeadEntryId,
      Long turnEndEntryId,
      Long threadId,
      String name,
      OpeningTurn firstTurn,
      Integer protocolMaxImages,
      String creationRequestHash) {
    return runtime.createExecutionBranch(
        sourceThreadId,
        expectedHeadEntryId,
        turnEndEntryId,
        threadId,
        name,
        firstTurn,
        preflight(
            firstTurn.actorId(),
            threadId,
            ignored -> creationBinding(firstTurn),
            protocolMaxImages),
        creationRequestHash);
  }

  /**
   * Joins the platform authorization transaction; placement, assets and image limits are resolved
   * first.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public TurnReceipt submitTurn(
      TurnCommand command, Integer protocolMaxImages, TurnIdentity appendTarget) {
    return runtime.submitTurn(
        command,
        preflight(
            command.actorId(),
            command.threadId(),
            sid -> turnBinding(command, sid, appendTarget),
            protocolMaxImages));
  }

  private AcceptancePreflight preflight(
      Long actorId,
      Long threadId,
      Function<Long, Binding> bindingBySession,
      Integer protocolMaxImages) {
    return (sessionId, message) -> {
      AgentMessage resolved =
          TempMessageAttachments.consume(
              tempReceipts, message, sessionId, threadId, () -> bindingBySession.apply(sessionId));
      return contentPreparer.prepare(actorId, sessionId, resolved, protocolMaxImages);
    };
  }

  private Binding turnBinding(TurnCommand command, Long sessionId, TurnIdentity appendTarget) {
    TurnIdentity.Placement placement;
    Long spaceId;
    if (command instanceof TurnCommand.Start start) {
      placement = start.placement();
      spaceId = start.spaceId();
    } else {
      placement = appendTarget.placement();
      spaceId = appendTarget.spaceId();
    }
    return placement == null || spaceId == null
        ? null
        : TempRelayAuthorization.threadBinding(
            placements,
            threadWorkspaces,
            command.actorId(),
            spaceId,
            sessionId,
            command.threadId(),
            placement.environmentId(),
            placement.cwd());
  }

  private static Binding creationBinding(OpeningTurn firstTurn) {
    if (firstTurn.placement() == null) {
      return null;
    }
    return new Binding(
        firstTurn.actorId(),
        firstTurn.spaceId(),
        null,
        null,
        TempRelayAuthorization.creationKeyHash(
            firstTurn.actorId(), firstTurn.spaceId(), firstTurn.idempotencyKey()),
        firstTurn.placement().environmentId(),
        firstTurn.placement().cwd());
  }
}
