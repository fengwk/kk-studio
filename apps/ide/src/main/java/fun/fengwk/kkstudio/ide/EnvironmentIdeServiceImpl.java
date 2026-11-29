package fun.fengwk.kkstudio.ide;

import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBindings.Binding;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenMode;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeReadViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewSnapshotDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewsDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayConstants;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeOpenMode;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.orchestration.ResourceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ResourceOwnership.Kind;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * IDE 视图控制服务实现：owner 在发任何命令前经事件节点核对 exact intent，然后通过既有 lease/READY 围栏下发一条 {@code IDE_COMMAND}。
 *
 * <p>所有可见状态只认 Daemon 返回的完整 {@code {revision, views}} 快照；Backend 只保留一个不可变高 revision 快照缓存。更高 revision
 * 原子替换，更低 revision 不生效，旧实例或旧 epoch 的回执、票据与授权清理都不能覆盖新绑定。绑定查询、容量、bootstrap 与数据面授权读取同一快照； 浏览器会话登记只保存
 * cookie。命令发送不确定时只返回 {@code IDE_OUTCOME_UNKNOWN}，仅 OPEN 按原 claim 纯读对账。
 */
public class EnvironmentIdeServiceImpl implements EnvironmentIdeService {

  /** 除普通关闭外，单条 IDE 命令的默认等待上限。 */
  public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofSeconds(30);

  private static final int MAX_ATTACHMENT_BYTES = 64 * 1024;
  private static final Duration ATTACHMENT_READ_TIMEOUT = Duration.ofSeconds(5);

  private final IdeCommandTransport transport;
  private final IdeBootstrapTicketService bootstrapTickets;
  private final IdeCommandCaller caller;
  private final IdeSnapshots snapshotBoundary;
  private final IdeBindings bindings;
  private final ResourceAccess resourceAccess;
  private final SessionBlobRefManager sessionBlobRefManager;
  private final StorageBlobRepository blobRepository;
  private final StorageBlobContentService blobContentService;

  public EnvironmentIdeServiceImpl(
      IdeCommandTransport transport,
      IdeBootstrapTicketService bootstrapTickets,
      IdeBrowserUseGateway browserUse,
      IdeViewSnapshotStore snapshots,
      Duration commandTimeout,
      ResourceAccess resourceAccess,
      SessionBlobRefManager sessionBlobRefManager,
      StorageBlobRepository blobRepository,
      StorageBlobContentService blobContentService) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.bootstrapTickets = Objects.requireNonNull(bootstrapTickets, "bootstrapTickets");
    IdeBrowserUseGateway requiredBrowserUse = Objects.requireNonNull(browserUse, "browserUse");
    IdeViewSnapshotStore requiredSnapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.caller = new IdeCommandCaller(transport, commandTimeout);
    this.snapshotBoundary =
        new IdeSnapshots(caller, transport, requiredSnapshots, bootstrapTickets);
    this.bindings = new IdeBindings(transport, requiredBrowserUse, snapshotBoundary);
    this.resourceAccess = Objects.requireNonNull(resourceAccess, "resourceAccess");
    this.sessionBlobRefManager =
        Objects.requireNonNull(sessionBlobRefManager, "sessionBlobRefManager");
    this.blobRepository = Objects.requireNonNull(blobRepository, "blobRepository");
    this.blobContentService = Objects.requireNonNull(blobContentService, "blobContentService");
  }

  @Override
  public EnvironmentIdeViewDTO openView(
      EnvironmentId environmentId, EnvironmentIdeOpenViewDTO request, StudioPrincipal principal) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    UUID userId = Objects.requireNonNull(principal, "principal").userId();
    UUID viewId = IdeInputs.requireViewId(request.getViewId());
    UUID browserSessionId =
        IdeUuids.requireInput(request.getBrowserSessionId(), "browserSessionId");
    UUID eventNodeId = IdeUuids.requireInput(request.getEventNodeId(), "eventNodeId");
    UUID connectionId = IdeUuids.requireInput(request.getConnectionId(), "connectionId");
    UUID claimId = IdeUuids.requireInput(request.getClaimId(), "claimId");
    EnvironmentIdeOpenMode requestMode = request.getMode();
    if (requestMode == null) {
      throw DomainException.validation("environment", "mode must be create or resume");
    }
    IdeOpenMode mode = IdeProtocol.protocolMode(requestMode);
    long expectedBindingEpoch =
        IdeInputs.requireOpenEpoch(requestMode, request.getExpectedBindingEpoch());
    String directory = IdeInputs.requireDirectory(request.getDirectory());

    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    String expectedDaemonInstanceId =
        IdeInputs.requireCurrentInstance(
            request.getExpectedDaemonInstanceId(),
            "expectedDaemonInstanceId is required for " + requestMode.wireValue(),
            identity);
    bindings.requireIntent(
        eventNodeId, connectionId, browserSessionId, environmentId, viewId, claimId, userId);
    if (bindings.boundUser(identity, viewId) != null) {
      bindings.requireUser(userId, identity, viewId);
    } else if (mode == IdeOpenMode.RESUME) {
      IdeViewSnapshotStore.View existing =
          snapshotBoundary
              .cachedView(identity, viewId)
              .orElseGet(
                  () ->
                      snapshotBoundary.refresh(environmentId, identity).find(viewId).orElse(null));
      if (existing == null) {
        throw IdeProtocol.viewGone("IDE view is gone; open a new view before retrying");
      }
      bindings.verifyOrRecoverViewUser(userId, identity, existing, browserSessionId);
    } else {
      IdeViewSnapshotStore.View existing =
          snapshotBoundary.refresh(environmentId, identity).find(viewId).orElse(null);
      if (existing != null) {
        bindings.verifyOrRecoverViewUser(userId, identity, existing, browserSessionId);
        if (!existing.claimId().equals(claimId)) {
          throw ResourceAccess.notFound();
        }
      }
    }

    boolean trackCreate = mode == IdeOpenMode.CREATE;
    if (trackCreate) {
      bindings.beginCreate(userId, identity, viewId);
    }
    boolean accepted = false;
    try {
      IdeCall result;
      try {
        result =
            caller.call(
                environmentId,
                openCommand(
                    mode,
                    viewId,
                    browserSessionId,
                    eventNodeId,
                    connectionId,
                    claimId,
                    expectedBindingEpoch,
                    expectedDaemonInstanceId,
                    directory));
      } catch (IdeCommandCaller.IdeOutcomeUnknownException error) {
        // 只按原 claimId 纯读对账；绝不重发 OPEN_VIEW 或任何终端/目录副作用。
        EnvironmentIdeViewDTO reconciled =
            reconcileOpen(
                environmentId,
                viewId,
                browserSessionId,
                eventNodeId,
                connectionId,
                claimId,
                identity,
                error,
                principal);
        accepted = true;
        return reconciled;
      }
      if (!result.reply().getOk()) {
        snapshotBoundary.acceptFailureSnapshot(result);
        throw IdeProtocol.rejection(result.reply());
      }
      IdeViewSnapshotStore.Snapshot snapshot = snapshotBoundary.requireReplySnapshot(result);
      IdeViewSnapshotStore.View view =
          requireOpenedView(snapshot, viewId, browserSessionId, eventNodeId, connectionId, claimId);
      bindings.bindUser(userId, identity, viewId);
      accepted = true;
      return publishOpen(identity, view, userId);
    } finally {
      if (trackCreate) {
        bindings.endCreate(identity, viewId, accepted);
      }
    }
  }

  private static IdeCommand openCommand(
      IdeOpenMode mode,
      UUID viewId,
      UUID browserSessionId,
      UUID eventNodeId,
      UUID connectionId,
      UUID claimId,
      long expectedBindingEpoch,
      String expectedDaemonInstanceId,
      String directory) {
    IdeCommand.Builder commandBuilder =
        IdeCommand.newBuilder()
            .setAction(IdeAction.OPEN_VIEW)
            .setViewId(viewId.toString())
            .setBrowserSessionId(browserSessionId.toString())
            .setEventNodeId(eventNodeId.toString())
            .setConnectionId(connectionId.toString())
            .setClaimId(claimId.toString())
            .setMode(mode)
            .setExpectedBindingEpoch(expectedBindingEpoch)
            .setExpectedDaemonInstanceId(expectedDaemonInstanceId);
    if (directory != null) {
      commandBuilder.setDirectory(directory);
    }
    return commandBuilder.build();
  }

  /**
   * 原 claim 结果未知时通过公开的纯读路径对账：只有 view/browserSession/eventNode/connection/claim 全部一致才认领。
   *
   * <p>快照不存在 view 是有效 absent 事实，但不是命令未执行的证明，因此保持 IDE_OUTCOME_UNKNOWN；实例已换代或出现更新的绑定则返回相应结构化原因。
   */
  private EnvironmentIdeViewDTO reconcileOpen(
      EnvironmentId environmentId,
      UUID viewId,
      UUID browserSessionId,
      UUID eventNodeId,
      UUID connectionId,
      UUID claimId,
      DaemonConnectionIdentity sentIdentity,
      IdeCommandCaller.IdeOutcomeUnknownException unknown,
      StudioPrincipal principal) {
    UUID userId = principal.userId();
    try {
      Optional<DaemonConnectionIdentity> current = transport.connectionIdentity(environmentId);
      if (current.isEmpty()) {
        throw unknown;
      }
      if (!current.get().equals(sentIdentity)) {
        throw IdeProtocol.viewGone("environment daemon instance has been replaced");
      }
      EnvironmentIdeReadViewDTO read = new EnvironmentIdeReadViewDTO();
      read.setBrowserSessionId(browserSessionId.toString());
      read.setEventNodeId(eventNodeId.toString());
      read.setConnectionId(connectionId.toString());
      read.setClaimId(claimId.toString());
      read.setExpectedDaemonInstanceId(sentIdentity.daemonInstanceId());
      EnvironmentIdeViewSnapshotDTO snapshot =
          readView(environmentId, viewId.toString(), read, principal);
      EnvironmentIdeViewDTO view = snapshot.getView();
      if (view == null) {
        throw unknown;
      }
      if (!browserSessionId.toString().equals(view.getBrowserSessionId())) {
        throw IdeProtocol.viewOwnedByOther();
      }
      if (!eventNodeId.toString().equals(view.getEventNodeId())
          || !connectionId.toString().equals(view.getConnectionId())
          || !claimId.toString().equals(view.getClaimId())) {
        throw IdeProtocol.staleBinding(
            "IDE binding changed before the unknown OPEN_VIEW outcome was read");
      }
      long bindingEpoch = IdeProtocol.requirePositiveEpoch(view.getBindingEpoch());
      String confirmedDirectory = IdeInputs.optionalProtocolPath(view.getDirectory(), "directory");
      String workspacePath =
          IdeInputs.requireProtocolPath(view.getWorkspacePath(), "workspacePath");
      bindings.bindUser(userId, sentIdentity, viewId);
      return publishOpen(
          sentIdentity,
          new IdeViewSnapshotStore.View(
              viewId,
              browserSessionId,
              eventNodeId,
              connectionId,
              claimId,
              bindingEpoch,
              confirmedDirectory,
              workspacePath,
              IdeProtocol.protocolState(IdeProtocol.requireViewState(view.getState()))),
          userId);
    } catch (IdeCommandCaller.IdeOutcomeUnknownException error) {
      throw IdeProtocol.outcomeUnknown(unknown.getMessage(), unknown);
    } catch (DomainException error) {
      // readView 只有在当前 READY 实例已不等于发送实例时才用 VIEW_GONE 表示真实换代；
      // 同一实例上的 intent 消失仍是命令结果未知，不能倒因为“未发送”。
      if ("VIEW_GONE".equals(error.reason())) {
        Optional<DaemonConnectionIdentity> currentAfter =
            transport.connectionIdentity(environmentId);
        if (currentAfter.isPresent() && !currentAfter.get().equals(sentIdentity)) {
          throw error;
        }
      }
      if ("VIEW_GONE".equals(error.reason()) || "IDE_UNAVAILABLE".equals(error.reason())) {
        unknown.addSuppressed(error);
        throw IdeProtocol.outcomeUnknown(unknown.getMessage(), unknown);
      }
      throw error;
    } catch (RuntimeException error) {
      unknown.addSuppressed(error);
      throw IdeProtocol.outcomeUnknown(unknown.getMessage(), unknown);
    }
  }

  /** 落实一次性入口票据；授权事实已经完全来自刚接受的权威快照。 */
  private EnvironmentIdeViewDTO publishOpen(
      DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view, UUID userId) {
    snapshotBoundary.requireCurrentGeneration(identity);
    String ticket =
        bootstrapTickets.issue(
            identity, view.viewId().toString(), view.bindingEpoch(), view.workspacePath(), userId);
    EnvironmentIdeViewDTO dto = IdeProtocol.toDto(identity, view);
    dto.setEntryUrl(
        IdeGatewayConstants.ROUTE_PREFIX
            + identity.environmentId()
            + "/"
            + view.viewId()
            + IdeGatewayConstants.BOOTSTRAP_ENDPOINT
            + "?token="
            + ticket);
    return dto;
  }

  @Override
  public EnvironmentIdeViewDTO changeDirectory(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeChangeDirectoryDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    UUID parsedViewId = IdeInputs.requireViewId(viewId);
    UUID browserSessionId =
        IdeUuids.requireInput(request.getBrowserSessionId(), "browserSessionId");
    long bindingEpoch = IdeInputs.requireEpoch(request.getBindingEpoch());
    String directory = IdeInputs.requireDirectory(request.getDirectory());
    if (directory == null) {
      throw DomainException.validation("environment", "directory must not be blank");
    }
    UUID userId = Objects.requireNonNull(principal, "principal").userId();
    Binding binding =
        requireAuthorizedBinding(
            environmentId,
            parsedViewId,
            browserSessionId,
            bindingEpoch,
            request.getExpectedDaemonInstanceId(),
            userId);
    IdeCommand command =
        IdeCommand.newBuilder()
            .setAction(IdeAction.CHANGE_DIRECTORY)
            .setViewId(parsedViewId.toString())
            .setBrowserSessionId(browserSessionId.toString())
            .setBindingEpoch(bindingEpoch)
            .setExpectedDaemonInstanceId(binding.identity().daemonInstanceId())
            .setDirectory(directory)
            .build();
    IdeCall result = caller.callConfirmed(environmentId, command);
    if (!result.reply().getOk()) {
      snapshotBoundary.acceptFailureSnapshot(result);
      throw IdeProtocol.rejection(result.reply());
    }
    IdeViewSnapshotStore.Snapshot snapshot =
        snapshotBoundary.requireReplySnapshotForBinding(result, binding.view());
    IdeViewSnapshotStore.View current =
        requireCurrentView(snapshot, binding.view(), parsedViewId, browserSessionId);
    return IdeProtocol.toDto(binding.identity(), current);
  }

  @Override
  public void focusTerminal(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    boundAction(environmentId, viewId, request, principal, IdeAction.FOCUS_TERMINAL);
  }

  @Override
  public void openAttachment(
      EnvironmentId environmentId,
      String viewId,
      String sessionId,
      String resourceId,
      StudioPrincipal principal,
      EnvironmentIdeViewBindingDTO request) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    UUID parsedViewId = IdeInputs.requireViewId(viewId);
    UUID parsedSessionId = IdeUuids.requireInput(sessionId, "sessionId");
    UUID parsedResourceId = IdeUuids.requireInput(resourceId, "resourceId");
    UUID browserSessionId =
        IdeUuids.requireInput(request.getBrowserSessionId(), "browserSessionId");
    long bindingEpoch = IdeInputs.requireEpoch(request.getBindingEpoch());
    StudioPrincipal requiredPrincipal = Objects.requireNonNull(principal, "principal");
    Binding binding =
        requireAuthorizedBinding(
            environmentId,
            parsedViewId,
            browserSessionId,
            bindingEpoch,
            request.getExpectedDaemonInstanceId(),
            requiredPrincipal.userId());
    resourceAccess.require(requiredPrincipal, Kind.SESSION, parsedSessionId);
    if (!sessionBlobRefManager.contains(parsedSessionId, parsedResourceId)) {
      throw DomainException.notFound("resource");
    }
    StorageBlob blob = blobRepository.getById(parsedResourceId);
    if (blob == null || blob.getState() != StorageBlobState.ACTIVE) {
      throw DomainException.notFound("resource");
    }
    requireSupportedAttachmentType(blob.getMediaType());
    byte[] bytes =
        blobContentService.withBlobStream(
            parsedResourceId,
            ReadDeadline.after(ATTACHMENT_READ_TIMEOUT),
            EnvironmentIdeServiceImpl::readAttachmentBytes);
    String text = decodeAttachment(bytes);
    IdeCommand command =
        bindingCommand(
                IdeAction.OPEN_ATTACHMENT, parsedViewId, browserSessionId, bindingEpoch, binding)
            .toBuilder()
            .setAttachmentId(parsedResourceId.toString())
            .setAttachmentText(text)
            .build();
    IdeCall result = caller.callConfirmed(environmentId, command);
    if (!result.reply().getOk()) {
      snapshotBoundary.acceptFailureSnapshot(result);
      throw IdeProtocol.rejection(result.reply());
    }
    snapshotBoundary.acceptOptionalSnapshot(result, binding.view());
  }

  @Override
  public void collapseMobile(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    boundAction(environmentId, viewId, request, principal, IdeAction.COLLAPSE_MOBILE);
  }

  private void boundAction(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal,
      IdeAction action) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    UUID parsedViewId = IdeInputs.requireViewId(viewId);
    UUID browserSessionId =
        IdeUuids.requireInput(request.getBrowserSessionId(), "browserSessionId");
    long bindingEpoch = IdeInputs.requireEpoch(request.getBindingEpoch());
    UUID userId = Objects.requireNonNull(principal, "principal").userId();
    Binding binding =
        requireAuthorizedBinding(
            environmentId,
            parsedViewId,
            browserSessionId,
            bindingEpoch,
            request.getExpectedDaemonInstanceId(),
            userId);
    IdeCall result =
        caller.callConfirmed(
            environmentId,
            bindingCommand(action, parsedViewId, browserSessionId, bindingEpoch, binding));
    if (!result.reply().getOk()) {
      snapshotBoundary.acceptFailureSnapshot(result);
      throw IdeProtocol.rejection(result.reply());
    }
    snapshotBoundary.acceptOptionalSnapshot(result, binding.view());
  }

  @Override
  public void closeView(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeCloseViewDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    UUID parsedViewId = IdeInputs.requireViewId(viewId);
    UUID browserSessionId =
        IdeUuids.requireInput(request.getBrowserSessionId(), "browserSessionId");
    long bindingEpoch = IdeInputs.requireEpoch(request.getBindingEpoch());
    boolean discard = request.isDiscard();
    UUID userId = Objects.requireNonNull(principal, "principal").userId();
    Binding binding =
        requireAuthorizedBinding(
            environmentId,
            parsedViewId,
            browserSessionId,
            bindingEpoch,
            request.getExpectedDaemonInstanceId(),
            userId);
    IdeCommand command =
        IdeCommand.newBuilder()
            .setAction(IdeAction.CLOSE_VIEW)
            .setViewId(parsedViewId.toString())
            .setBrowserSessionId(browserSessionId.toString())
            .setBindingEpoch(bindingEpoch)
            .setExpectedDaemonInstanceId(binding.identity().daemonInstanceId())
            .setDiscard(discard)
            .build();
    IdeCall result = caller.callConfirmed(environmentId, command);
    if (!result.reply().getOk()) {
      snapshotBoundary.acceptFailureSnapshot(result);
      if (IdeProtocol.isViewGone(result.reply())) {
        bindings.evictView(binding.identity(), parsedViewId);
        revokeExactBinding(binding.identity(), parsedViewId, bindingEpoch);
      }
      throw IdeProtocol.rejection(result.reply());
    }
    IdeViewSnapshotStore.Snapshot snapshot =
        snapshotBoundary.requireReplySnapshotForBinding(result, binding.view());
    IdeViewSnapshotStore.View current = snapshot.find(parsedViewId).orElse(null);
    if (current != null) {
      if (!current.browserSessionId().equals(browserSessionId)) {
        throw IdeProtocol.viewOwnedByOther();
      }
      if (!IdeSnapshots.sameBinding(current, binding.view())) {
        throw IdeProtocol.staleBinding("IDE close result belongs to an older binding");
      }
      if (current.state() == IdeViewState.OPEN) {
        throw IdeProtocol.protocolFailure(
            "daemon reported close success while the view remains open");
      }
    } else {
      bindings.evictView(binding.identity(), parsedViewId);
    }
    revokeExactBinding(binding.identity(), parsedViewId, bindingEpoch);
  }

  /** owner 的当前视图快照；不创建视图，也不续租。只供本节点 lease 续租读取，不经跨节点转发。 */
  public EnvironmentIdeViewsDTO listViews(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    IdeViewSnapshotStore.Snapshot snapshot = snapshotBoundary.refresh(environmentId, identity);
    return IdeProtocol.toViews(identity, snapshot);
  }

  @Override
  public EnvironmentIdeViewSnapshotDTO readView(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeReadViewDTO request,
      StudioPrincipal principal) {
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(request, "request");
    UUID parsedViewId = IdeInputs.requireViewId(viewId);
    UUID browserSessionId =
        IdeUuids.requireInput(request.getBrowserSessionId(), "browserSessionId");
    UUID eventNodeId = IdeUuids.requireInput(request.getEventNodeId(), "eventNodeId");
    UUID connectionId = IdeUuids.requireInput(request.getConnectionId(), "connectionId");
    UUID claimId = IdeUuids.requireInput(request.getClaimId(), "claimId");
    String expectedDaemonInstanceId =
        IdeInputs.optionalInstance(request.getExpectedDaemonInstanceId());

    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    if (expectedDaemonInstanceId != null
        && !expectedDaemonInstanceId.equals(identity.daemonInstanceId())) {
      throw IdeProtocol.viewGone("environment daemon instance has been replaced");
    }
    bindings.requireIntent(
        eventNodeId,
        connectionId,
        browserSessionId,
        environmentId,
        parsedViewId,
        claimId,
        principal.userId());
    IdeViewSnapshotStore.Snapshot snapshot = snapshotBoundary.refresh(environmentId, identity);
    IdeViewSnapshotStore.View view = snapshot.find(parsedViewId).orElse(null);
    if (view != null) {
      bindings.verifyOrRecoverViewUser(principal.userId(), identity, view, browserSessionId);
      if (!view.browserSessionId().equals(browserSessionId)) {
        throw IdeProtocol.viewOwnedByOther();
      }
    }
    EnvironmentIdeViewSnapshotDTO dto = new EnvironmentIdeViewSnapshotDTO();
    dto.setDaemonInstanceId(identity.daemonInstanceId());
    dto.setRevision(snapshot.revision());
    dto.setView(view == null ? null : IdeProtocol.toDto(identity, view));
    return dto;
  }

  private Binding requireAuthorizedBinding(
      EnvironmentId environmentId,
      UUID viewId,
      UUID browserSessionId,
      long bindingEpoch,
      String expectedDaemonInstanceId,
      UUID userId) {
    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    bindings.requireKnownUserIfPresent(userId, identity, viewId);
    IdeInputs.requireCurrentInstance(
        expectedDaemonInstanceId, "expectedDaemonInstanceId is required", identity);
    if (bindings.boundUser(identity, viewId) == null) {
      IdeViewSnapshotStore.View view =
          snapshotBoundary
              .cachedView(identity, viewId)
              .orElseGet(
                  () ->
                      snapshotBoundary.refresh(environmentId, identity).find(viewId).orElse(null));
      if (view == null) {
        throw IdeProtocol.viewGone("IDE view is gone; open a new view before retrying");
      }
      bindings.verifyOrRecoverViewUser(userId, identity, view, browserSessionId);
    }
    Binding binding =
        bindings.requireBinding(
            environmentId,
            viewId,
            browserSessionId,
            bindingEpoch,
            expectedDaemonInstanceId,
            userId);
    bindings.bindUser(userId, binding.identity(), viewId);
    return binding;
  }

  UUID boundUser(DaemonConnectionIdentity identity, UUID viewId) {
    UUID bound = bindings.boundUser(identity, viewId);
    return bound != null ? bound : boundUser(identity.environmentId(), viewId);
  }

  UUID boundUser(EnvironmentId environmentId, UUID viewId) {
    return transport
        .connectionIdentity(environmentId)
        .map(identity -> bindings.boundUser(identity, viewId))
        .orElse(null);
  }

  void recoverUserBinding(DaemonConnectionIdentity identity, UUID viewId, UUID userId) {
    if (snapshotBoundary.cachedView(identity, viewId).isPresent()) {
      bindings.recoverUserIfUnbound(userId, identity, viewId);
    }
  }

  int trackedUserBindingCount() {
    return bindings.trackedUserBindingCount();
  }

  private static void requireSupportedAttachmentType(String value) {
    if (value == null || value.isBlank()) {
      throw DomainException.validation("attachment", "attachment media type is unsupported");
    }
    MediaType mediaType;
    try {
      mediaType = MediaType.parseMediaType(value);
    } catch (InvalidMediaTypeException error) {
      throw DomainException.validation("attachment", "attachment media type is unsupported");
    }
    String type = mediaType.getType().toLowerCase(Locale.ROOT);
    String subtype = mediaType.getSubtype().toLowerCase(Locale.ROOT);
    boolean supported =
        type.equals("text")
            || type.equals("application")
                && (subtype.equals("json") || subtype.equals("xml") || subtype.equals("yaml"));
    Charset charset;
    try {
      charset = mediaType.getCharset();
    } catch (IllegalArgumentException error) {
      throw DomainException.validation("attachment", "attachment media type is unsupported");
    }
    if (!supported || charset != null && !StandardCharsets.UTF_8.equals(charset)) {
      throw DomainException.validation("attachment", "attachment media type is unsupported");
    }
  }

  private static byte[] readAttachmentBytes(InputStream input) {
    try {
      byte[] bytes = input.readNBytes(MAX_ATTACHMENT_BYTES + 1);
      if (bytes.length > MAX_ATTACHMENT_BYTES) {
        throw DomainException.validation("attachment", "attachment exceeds 64 KiB");
      }
      return bytes;
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static String decodeAttachment(byte[] bytes) {
    final String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
    } catch (CharacterCodingException error) {
      throw DomainException.validation("attachment", "attachment must be valid UTF-8 text");
    }
    if (text.codePoints()
        .anyMatch(
            codePoint ->
                Character.isISOControl(codePoint)
                    && codePoint != '\t'
                    && codePoint != '\n'
                    && codePoint != '\r')) {
      throw DomainException.validation("attachment", "attachment must be text, not binary data");
    }
    return text;
  }

  private static IdeCommand bindingCommand(
      IdeAction action, UUID viewId, UUID browserSessionId, long bindingEpoch, Binding binding) {
    return IdeCommand.newBuilder()
        .setAction(action)
        .setViewId(viewId.toString())
        .setBrowserSessionId(browserSessionId.toString())
        .setBindingEpoch(bindingEpoch)
        .setExpectedDaemonInstanceId(binding.identity().daemonInstanceId())
        .build();
  }

  private IdeViewSnapshotStore.View requireOpenedView(
      IdeViewSnapshotStore.Snapshot snapshot,
      UUID viewId,
      UUID browserSessionId,
      UUID eventNodeId,
      UUID connectionId,
      UUID claimId) {
    IdeViewSnapshotStore.View view =
        snapshot
            .find(viewId)
            .orElseThrow(
                () ->
                    IdeProtocol.protocolFailure(
                        "daemon opened view is missing from its IDE snapshot"));
    if (!view.browserSessionId().equals(browserSessionId)) {
      throw IdeProtocol.viewOwnedByOther();
    }
    if (!view.eventNodeId().equals(eventNodeId)
        || !view.connectionId().equals(connectionId)
        || !view.claimId().equals(claimId)) {
      throw IdeProtocol.staleBinding("daemon opened a different IDE binding for this claim");
    }
    return view;
  }

  private IdeViewSnapshotStore.View requireCurrentView(
      IdeViewSnapshotStore.Snapshot snapshot,
      IdeViewSnapshotStore.View expected,
      UUID viewId,
      UUID browserSessionId) {
    IdeViewSnapshotStore.View view =
        snapshot
            .find(viewId)
            .orElseThrow(
                () -> IdeProtocol.viewGone("IDE view is gone; open a new view before retrying"));
    if (!view.browserSessionId().equals(browserSessionId)) {
      throw IdeProtocol.viewOwnedByOther();
    }
    if (!IdeSnapshots.sameBinding(view, expected)) {
      throw IdeProtocol.staleBinding("IDE view binding has been replaced");
    }
    return view;
  }

  private void revokeExactBinding(
      DaemonConnectionIdentity identity, UUID viewId, long bindingEpoch) {
    bootstrapTickets.revoke(identity, viewId.toString(), bindingEpoch);
  }
}
