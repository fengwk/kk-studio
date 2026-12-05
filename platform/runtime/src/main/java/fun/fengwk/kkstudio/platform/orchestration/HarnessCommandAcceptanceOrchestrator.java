package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;
import fun.fengwk.kkstudio.platform.storage.service.TempCreationBindingHash;
import fun.fengwk.kkstudio.platform.storage.service.TempUploadReceiptService;
import fun.fengwk.kkstudio.platform.storage.service.model.TempUploadReceipt.Binding;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Harness 命令接受与用户消息内容物化的事务边界。
 *
 * <p>创建与既有 Thread 写入分别由调用方选择入口；Runtime 接受和附件物化在同一物理事务内完成。
 */
@Service
public class HarnessCommandAcceptanceOrchestrator {

  private final ObjectProvider<HarnessRuntime> runtimes;
  private final StorageUploadService uploadService;
  private final TempUploadReceiptService tempReceipts;
  private final SessionBlobRefManager refManager;
  private final ModelImageCountLimitResolver modelImageCountLimitResolver;
  private final UserMessageContentPreparer contentPreparer;

  public HarnessCommandAcceptanceOrchestrator(
      ObjectProvider<HarnessRuntime> runtimes,
      StorageUploadService uploadService,
      SessionBlobRefManager refManager,
      StorageBlobManager blobManager,
      SystemSettingsSnapshot settingsSnapshot,
      ModelImageCountLimitResolver modelImageCountLimitResolver,
      TempUploadReceiptService tempReceipts) {
    this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
    this.tempReceipts = tempReceipts;
    this.uploadService = Objects.requireNonNull(uploadService, "uploadService");
    this.refManager = Objects.requireNonNull(refManager, "refManager");
    this.modelImageCountLimitResolver =
        Objects.requireNonNull(modelImageCountLimitResolver, "modelImageCountLimitResolver");
    this.contentPreparer =
        new UserMessageContentPreparer(
            this.refManager,
            Objects.requireNonNull(blobManager, "blobManager"),
            this::consumeAttachment,
            () -> settingsSnapshot.get().storageMedia().imageTier(),
            () -> settingsSnapshot.get().storageMedia().maxImagesPerRequest());
  }

  /** Typed placement inputs supplied by the product creation transaction. */
  public record CreationBinding(UUID chatSpaceId, UUID createKey, UUID environmentId, String cwd) {
    public CreationBinding {
      Objects.requireNonNull(chatSpaceId, "chatSpaceId");
      Objects.requireNonNull(createKey, "createKey");
      Objects.requireNonNull(environmentId, "environmentId");
      Objects.requireNonNull(cwd, "cwd");
    }

    private Binding forActor(UUID actorId) {
      return new Binding(
          actorId,
          chatSpaceId,
          null,
          TempCreationBindingHash.sha256(actorId, chatSpaceId, createKey),
          environmentId,
          cwd);
    }
  }

  /** The caller locks the workspace and records the new placement in this physical transaction. */
  @Transactional(propagation = Propagation.MANDATORY)
  public AcceptedCommands createSession(UUID userId, AcceptCommandsCommand command) {
    return createSession(userId, command, null);
  }

  /** The product caller supplies its locked placement and canonical creation key. */
  @Transactional(propagation = Propagation.MANDATORY)
  public AcceptedCommands createSession(
      UUID userId, AcceptCommandsCommand command, CreationBinding creation) {
    Binding tempBinding = creation == null ? null : creation.forActor(userId);
    if (!(command.target() instanceof AcceptCommandsTarget.NewRootSession)) {
      throw new IllegalArgumentException("session creation requires a new root target");
    }
    return requireRuntime()
        .acceptCommands(
            command.withSubmitter(userId),
            (session, commands, copiedEntries, branchSettings) ->
                prepareUserContents(
                    userId,
                    session.id(),
                    TempMessageAttachments.consume(tempReceipts, commands, () -> tempBinding),
                    branchSettings));
  }

  /**
   * 接受既有 Thread 的通用命令批：target 由调用方从 path 与精确 cursor 组合。
   *
   * <p>Runtime 从 Thread 解析 Session，preflight 在同一事务内完成 USER_MESSAGE 附件物化与 RESOURCE 的 Session
   * 校验；本服务不改写目标 Thread 的所属事实。
   */
  @Transactional
  public AcceptedCommands acceptOnThread(UUID userId, AcceptCommandsCommand command) {
    Objects.requireNonNull(command, "command");
    if (!(command.target() instanceof AcceptCommandsTarget.Thread)) {
      throw new IllegalArgumentException("thread command acceptance requires a THREAD target");
    }
    HarnessRuntime runtime = requireRuntime();
    AcceptancePreflight preflight =
        (session, commands, copiedEntries, branchSettings) ->
            prepareUserContents(
                userId,
                session.id(),
                TempMessageAttachments.consume(tempReceipts, commands, () -> null),
                branchSettings);
    return runtime.acceptCommands(command.withSubmitter(userId), preflight);
  }

  /** Joins the product transaction; placement is inserted through the hook under pre-held locks. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<TurnReceipt> createSession(
      UUID sessionId,
      UUID threadId,
      String name,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<UUID> insertPlacement,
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

  /** Consumes creation-bound Temp receipts under the caller's locked ChatSpace placement. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<TurnReceipt> createSession(
      UUID sessionId,
      UUID threadId,
      String name,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<UUID> insertPlacement,
      Integer protocolMaxImages,
      UUID chatSpaceId) {
    Binding binding = null;
    if (chatSpaceId != null && firstTurn != null && firstTurn.placement() != null) {
      var placement = firstTurn.placement();
      binding =
          new CreationBinding(
                  chatSpaceId,
                  firstTurn.idempotencyKey(),
                  placement.environmentId(),
                  placement.cwd())
              .forActor(firstTurn.actorId());
    }
    return requireRuntime()
        .createSession(
            sessionId,
            threadId,
            name,
            initialSettings,
            firstTurn,
            insertPlacement,
            openingPreflight(firstTurn, protocolMaxImages, binding));
  }

  /** Joins the product transaction and copies only visible history into the new session. */
  @Transactional(propagation = Propagation.MANDATORY)
  public ThreadState createForkedSession(
      UUID sessionId,
      UUID threadId,
      String name,
      UUID sourceSessionId,
      UUID sourceThreadId,
      UUID turnEndEntryId,
      Consumer<UUID> insertPlacement) {
    var runtime = requireRuntime();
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
            SessionEntryResources.retainCopied(refManager, sourceSessionId, target, entries));
  }

  /** Joins the product transaction; the caller has already authorized the source and assets. */
  @Transactional(propagation = Propagation.MANDATORY)
  public TurnReceipt createExecutionBranch(
      UUID sourceThreadId,
      UUID expectedHeadEntryId,
      UUID turnEndEntryId,
      UUID threadId,
      String name,
      OpeningTurn firstTurn,
      Integer protocolMaxImages) {
    return requireRuntime()
        .createExecutionBranch(
            sourceThreadId,
            expectedHeadEntryId,
            turnEndEntryId,
            threadId,
            name,
            firstTurn,
            openingPreflight(firstTurn, protocolMaxImages, null));
  }

  private AcceptancePreflight openingPreflight(
      OpeningTurn firstTurn, Integer protocolMaxImages, Binding tempBinding) {
    return firstTurn == null
        ? AcceptancePreflight.IDENTITY
        : (session, commands, copiedEntries, branchSettings) ->
            contentPreparer.prepare(
                firstTurn.actorId(),
                session.id(),
                TempMessageAttachments.consume(tempReceipts, commands, () -> tempBinding),
                protocolMaxImages);
  }

  /**
   * Joins the platform authorization transaction; placement, assets and image limits are resolved
   * first.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public TurnReceipt submitTurn(
      TurnCommand command, Integer protocolMaxImages, TurnIdentity appendTarget) {
    return requireRuntime()
        .submitTurn(
            command,
            (session, commands, copiedEntries, branchSettings) ->
                contentPreparer.prepare(
                    command.actorId(),
                    session.id(),
                    TempMessageAttachments.consume(
                        tempReceipts,
                        commands,
                        () -> turnBinding(command, session.id(), appendTarget)),
                    protocolMaxImages));
  }

  private static Binding turnBinding(
      TurnCommand command, UUID sessionId, TurnIdentity appendTarget) {
    TurnIdentity.Placement placement;
    String source;
    if (command instanceof TurnCommand.Start start) {
      placement = start.placement();
      source = start.authorizationSource();
    } else {
      placement = appendTarget.placement();
      source = appendTarget.authorizationSource();
    }
    return placement == null
        ? null
        : new Binding(
            command.actorId(),
            HarnessTurnAuthorization.authorizedSpace(source),
            sessionId,
            null,
            placement.environmentId(),
            placement.cwd());
  }

  /**
   * 准备 USER_MESSAGE 内容：瞬时 ATTACHMENT(uploadId) 物化为 durable RESOURCE，已有 RESOURCE 校验 Session
   * ownership；保持 idempotencyKey/requestHash 不变。转换核心与只读请求预览共用 {@link UserMessageContentPreparer}，两者仅
   * READY upload 的取得方式不同。
   */
  private List<NewThreadCommand> prepareUserContents(
      UUID userId, UUID sessionId, List<NewThreadCommand> commands, BranchSettings branchSettings) {
    if (commands.stream()
        .noneMatch(command -> command.payload() instanceof UserMessageCommandPayload)) {
      return contentPreparer.prepare(userId, sessionId, commands, null);
    }
    for (NewThreadCommand command : commands) {
      if (command.payload() instanceof SetExecutionCommandPayload setExecution) {
        branchSettings = branchSettings.withExecution(setExecution.execution());
      }
    }
    Integer protocolMaxImages = modelImageCountLimitResolver.resolve(branchSettings);
    return contentPreparer.prepare(userId, sessionId, commands, protocolMaxImages);
  }

  /**
   * 消费一个 READY upload：锁定上传行（PENDING / 过期 / 不存在确定性拒绝）、以上传行权威文件名与权威媒体类型构造 RESOURCE、写 session blob
   * ref（retain 先于 release）、标记已消费上传 cleanup（release 其引用）。全部在同一外事务内，失败整体回滚；S3 清理由提交后的 Storage
   * Maintenance 完成。
   */
  private UserMessageContentPreparer.ReadyAttachment consumeAttachment(
      UUID userId, UUID sessionId, UUID uploadId) {
    StorageUploadService.ReadyUpload ready;
    try {
      ready = uploadService.lockReady(uploadId, userId);
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.NOT_FOUND || !"upload".equals(error.resource())) {
        throw error;
      }
      throw DomainException.validation("attachment", "Attachment upload cannot be consumed");
    }
    refManager.retainRef(sessionId, ready.blobId());
    uploadService.delete(uploadId);
    return new UserMessageContentPreparer.ReadyAttachment(
        ready.blobId(),
        ready.filename(),
        ready.originalWidth(),
        ready.originalHeight(),
        ready.storedWidth(),
        ready.storedHeight());
  }

  private HarnessRuntime requireRuntime() {
    HarnessRuntime runtime = runtimes.getIfAvailable();
    if (runtime == null) {
      throw new IllegalStateException("harness runtime is not available in this deployment");
    }
    return runtime;
  }
}
