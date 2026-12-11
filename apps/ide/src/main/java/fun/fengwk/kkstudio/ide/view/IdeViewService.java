package fun.fengwk.kkstudio.ide.view;

import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeOpenAdmission;
import fun.fengwk.kkstudio.ide.browser.IdeOpenIntent;
import fun.fengwk.kkstudio.ide.daemon.IdeCall;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandCaller;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.daemon.IdeRequest;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeChangeDirectoryDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeCloseViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeManagedWindowDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeOpenViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewBindingDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewDTO;
import fun.fengwk.kkstudio.ide.dto.EnvironmentIdeViewsDTO;
import fun.fengwk.kkstudio.ide.gateway.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeBindings.Binding;
import fun.fengwk.kkstudio.ide.view.IdeBindings.OwnerEvidence;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeAction;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeCommand;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeOpenMode;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.OneTimeTicketStore;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * IDE 视图控制服务：owner 必须获得事件节点的首次开窗许可，并复核 READY 实例，才能发送一条 {@code OPEN_VIEW}。
 *
 * <p>所有可见状态只认 Daemon 返回的完整 {@code {revision, views}} 快照；Backend 只保留一个不可变高 revision 快照缓存。更高 revision
 * 原子替换，更低 revision 不生效，旧实例或旧 epoch 的回执、票据与授权清理都不能覆盖新绑定。绑定查询、容量、bootstrap 与数据面授权读取同一快照； 浏览器会话登记只保存
 * cookie。命令发送不确定时只返回 {@code IDE_OUTCOME_UNKNOWN}，仅 OPEN 按原 claim 纯读对账。
 */
public class IdeViewService {

  /** 除普通关闭外，单条 IDE 命令的默认等待上限。 */
  public static final Duration DEFAULT_COMMAND_TIMEOUT = Duration.ofSeconds(30);

  private static final int MAX_ATTACHMENT_BYTES = 64 * 1024;
  private static final Duration ATTACHMENT_READ_TIMEOUT = Duration.ofSeconds(5);

  private final IdeCommandTransport transport;
  private final IdeBrowserUseAccess browserUse;
  private final IdeBootstrapTicketService bootstrapTickets;
  private final IdeCommandCaller caller;
  private final IdeSnapshots snapshotBoundary;
  // Bound lock count without retaining every ended browser connection.
  private final List<Object> bindingOffers =
      IntStream.range(0, 64).mapToObj(i -> new Object()).toList();
  private final IdeBindings bindings;
  private final ChatSpaceAccess chatSpaceAccess;
  private final SessionBlobAccess sessionBlobAccess;
  private final StorageBlobContentService blobContentService;
  private final IdeDataGrantService ideDataGrants;

  public IdeViewService(
      IdeCommandTransport transport,
      IdeBootstrapTicketService bootstrapTickets,
      IdeBrowserUseAccess browserUse,
      IdeViewSnapshotStore snapshots,
      Duration commandTimeout,
      ChatSpaceAccess chatSpaceAccess,
      SessionBlobAccess sessionBlobAccess,
      StorageBlobContentService blobContentService) {
    this(
        transport,
        bootstrapTickets,
        browserUse,
        snapshots,
        commandTimeout,
        chatSpaceAccess,
        sessionBlobAccess,
        blobContentService,
        null);
  }

  public IdeViewService(
      IdeCommandTransport transport,
      IdeBootstrapTicketService bootstrapTickets,
      IdeBrowserUseAccess browserUse,
      IdeViewSnapshotStore snapshots,
      Duration commandTimeout,
      ChatSpaceAccess chatSpaceAccess,
      SessionBlobAccess sessionBlobAccess,
      StorageBlobContentService blobContentService,
      IdeDataGrantService ideDataGrants) {
    this.transport = Objects.requireNonNull(transport, "transport");
    this.bootstrapTickets = Objects.requireNonNull(bootstrapTickets, "bootstrapTickets");
    this.browserUse = Objects.requireNonNull(browserUse, "browserUse");
    IdeViewSnapshotStore requiredSnapshots = Objects.requireNonNull(snapshots, "snapshots");
    this.caller = new IdeCommandCaller(transport, commandTimeout);
    this.snapshotBoundary =
        new IdeSnapshots(caller, transport, requiredSnapshots, bootstrapTickets);
    this.bindings = new IdeBindings(transport, browserUse, snapshotBoundary);
    this.chatSpaceAccess = Objects.requireNonNull(chatSpaceAccess, "chatSpaceAccess");
    this.sessionBlobAccess = Objects.requireNonNull(sessionBlobAccess, "sessionBlobAccess");
    this.blobContentService = Objects.requireNonNull(blobContentService, "blobContentService");
    this.ideDataGrants = ideDataGrants;
  }

  public EnvironmentIdeViewDTO openView(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeOpenViewDTO request,
      StudioPrincipal principal,
      StudioSessionDigest studioSessionDigest,
      String studioOrigin,
      String ideOrigin) {
    Objects.requireNonNull(studioSessionDigest, "studioSessionDigest");
    Objects.requireNonNull(studioOrigin, "studioOrigin");
    Objects.requireNonNull(ideOrigin, "ideOrigin");
    UUID parsedViewId = IdeInputs.requireViewId(viewId);
    UUID userId = principal.userId();
    UUID browserSessionId = IdeUuids.requireInput(request.browserSessionId(), "browserSessionId");
    ConnectionIdentity connection =
        new ConnectionIdentity(
            IdeUuids.requireInput(request.eventNodeId(), "eventNodeId"),
            IdeUuids.requireInput(request.connectionId(), "connectionId"));
    UUID claimId = IdeUuids.requireInput(request.claimId(), "claimId");
    IdeOpenIntent intent;
    UUID chatSpaceId;
    long intentRevision;
    try {
      intentRevision = DecimalLongs.parsePositive(request.intentRevision(), "intentRevision");
      intent = request.toIntent();
      chatSpaceId = request.parsedChatSpaceId();
    } catch (IllegalArgumentException error) {
      throw DomainException.validation("environment", error.getMessage());
    }
    requireEnvironmentUse(userId, environmentId, chatSpaceId);

    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    UUID candidate = IdeProtocol.protocolUuid(identity.daemonInstanceId(), "daemonInstanceId");
    if (intent.expectedDaemonInstanceId() != null
        && !intent.expectedDaemonInstanceId().equals(candidate)) {
      throw IdeProtocol.viewGone("environment daemon instance has been replaced");
    }
    IdeOpenAdmission.Request admission =
        new IdeOpenAdmission.Request(
            connection,
            userId,
            browserSessionId,
            environmentId,
            parsedViewId,
            claimId,
            intentRevision,
            intent,
            candidate);
    IdeCall result;
    String subjectPublicKey = null;
    try {
      IdeCommand command = null;
      IdeRequest offered = null;
      synchronized (bindingOfferLock(environmentId, connection)) {
        IdeOpenAdmission.Result permit = browserUse.admit(admission);
        if (!permit.daemonInstanceId().equals(candidate)) {
          throw IdeProtocol.staleBinding("IDE admission belongs to a different daemon instance");
        }
        subjectPublicKey = permit.publicKey();
        if (!(intent instanceof IdeOpenIntent.Recover)
            && permit.decision() == IdeOpenAdmission.Decision.FIRST) {
          command = prepareOpenCommand(admission, identity, chatSpaceId);
          snapshotBoundary.requireCurrentGeneration(identity);
          requireEnvironmentUse(userId, environmentId, chatSpaceId);
          offered = caller.offer(environmentId, command);
        }
      }
      if (offered == null) {
        return readOpenResult(
            admission,
            identity,
            null,
            chatSpaceId,
            studioSessionDigest,
            studioOrigin,
            ideOrigin,
            subjectPublicKey);
      }
      result = caller.await(offered, command);
    } catch (IdeCommandCaller.IdeOutcomeUnknownException error) {
      return readOpenResult(
          admission,
          identity,
          error,
          chatSpaceId,
          studioSessionDigest,
          studioOrigin,
          ideOrigin,
          subjectPublicKey);
    }
    if (!result.identity().equals(identity)) {
      throw IdeProtocol.staleBinding("IDE open result belongs to a replaced daemon instance");
    }
    if (!result.reply().getOk()) {
      snapshotBoundary.acceptFailureSnapshot(result);
      throw IdeProtocol.rejection(result.reply());
    }
    IdeViewSnapshotStore.View view =
        snapshotBoundary
            .requireReplySnapshot(result)
            .find(parsedViewId)
            .orElseThrow(
                () ->
                    IdeProtocol.protocolFailure(
                        "daemon opened view is missing from its IDE snapshot"));
    return publishOpen(
        admission,
        identity,
        view,
        OwnerEvidence.VERIFIED,
        chatSpaceId,
        studioSessionDigest,
        studioOrigin,
        ideOrigin,
        subjectPublicKey);
  }

  private IdeCommand prepareOpenCommand(
      IdeOpenAdmission.Request admission, DaemonConnectionIdentity identity, UUID chatSpaceId) {
    if (admission.intent() instanceof IdeOpenIntent.Resume resume) {
      requireResumableView(admission, identity, resume.expectedBindingEpoch(), chatSpaceId);
      return openCommand(
          admission, IdeOpenMode.RESUME, resume.expectedBindingEpoch(), null, chatSpaceId);
    }
    // 缓存只能拒绝同名创建，不能以缓存未命中为由预读或接管原视图。
    bindings.requireKnownUserIfPresent(admission.userId(), identity, admission.viewId());
    if (snapshotBoundary.cachedView(identity, admission.viewId()).isPresent()) {
      throw IdeProtocol.staleBinding("IDE view already exists");
    }
    return openCommand(
        admission,
        IdeOpenMode.CREATE,
        0,
        ((IdeOpenIntent.Create) admission.intent()).directory(),
        chatSpaceId);
  }

  private void requireResumableView(
      IdeOpenAdmission.Request admission,
      DaemonConnectionIdentity identity,
      long expectedEpoch,
      UUID chatSpaceId) {
    bindings.requireKnownUserIfPresent(admission.userId(), identity, admission.viewId());
    IdeViewSnapshotStore.View existing =
        snapshotBoundary
            .cachedView(identity, admission.viewId())
            .orElseGet(
                () ->
                    snapshotBoundary
                        .refresh(admission.environmentId(), identity)
                        .find(admission.viewId())
                        .orElseThrow(
                            () ->
                                IdeProtocol.viewGone(
                                    "IDE view is gone; open a new view before retrying")));
    if (!existing.browserSessionId().equals(admission.browserSessionId())) {
      throw IdeProtocol.viewOwnedByOther();
    }
    if (existing.bindingEpoch() != expectedEpoch) {
      throw IdeProtocol.staleBinding("IDE view binding has been replaced");
    }
    IdeBindings.requireSameScope(existing, chatSpaceId);
    bindings.confirmUser(identity, existing, admission.userId(), OwnerEvidence.EXISTING);
  }

  private static IdeCommand openCommand(
      IdeOpenAdmission.Request admission,
      IdeOpenMode mode,
      long expectedBindingEpoch,
      String directory,
      UUID chatSpaceId) {
    IdeCommand.Builder commandBuilder =
        IdeCommand.newBuilder()
            .setAction(IdeAction.OPEN_VIEW)
            .setViewId(admission.viewId().toString())
            .setBrowserSessionId(admission.browserSessionId().toString())
            .setEventNodeId(admission.identity().eventNodeId().toString())
            .setConnectionId(admission.identity().connectionId().toString())
            .setClaimId(admission.claimId().toString())
            .setMode(mode)
            .setExpectedBindingEpoch(expectedBindingEpoch)
            .setExpectedDaemonInstanceId(admission.candidateDaemonInstanceId().toString());
    if (directory != null) {
      commandBuilder.setDirectory(directory);
    }
    if (chatSpaceId != null) {
      commandBuilder.setChatSpaceId(chatSpaceId.toString());
    }
    return commandBuilder.build();
  }

  /** 只读一次，不把缺少回执或视图当成命令未发送的证据。 */
  private EnvironmentIdeViewDTO readOpenResult(
      IdeOpenAdmission.Request admission,
      DaemonConnectionIdentity identity,
      IdeCommandCaller.IdeOutcomeUnknownException unknown,
      UUID chatSpaceId,
      StudioSessionDigest studioSessionDigest,
      String studioOrigin,
      String ideOrigin,
      String subjectPublicKey) {
    DaemonConnectionIdentity current =
        transport.connectionIdentity(admission.environmentId()).orElse(null);
    if (current == null) {
      throw IdeProtocol.outcomeUnknown(
          "IDE open result cannot be read without its READY instance", unknown);
    }
    if (!current.equals(identity)) {
      throw IdeProtocol.viewGone("environment daemon instance has been replaced");
    }
    IdeViewSnapshotStore.Snapshot snapshot;
    try {
      snapshot = snapshotBoundary.refresh(admission.environmentId(), identity);
    } catch (DomainException error) {
      if (unknown == null) {
        throw error;
      }
      unknown.addSuppressed(error);
      throw IdeProtocol.outcomeUnknown(unknown.getMessage(), unknown);
    }
    IdeViewSnapshotStore.View view =
        snapshot
            .find(admission.viewId())
            .orElseThrow(
                () ->
                    IdeProtocol.outcomeUnknown(
                        "IDE open result is not present in the daemon snapshot", unknown));
    if (admission.intent() instanceof IdeOpenIntent.Resume resume
        && view.browserSessionId().equals(admission.browserSessionId())
        && view.bindingEpoch() == resume.expectedBindingEpoch()) {
      throw IdeProtocol.outcomeUnknown(
          "IDE resume is not confirmed by the current snapshot", unknown);
    }
    return publishOpen(
        admission,
        identity,
        view,
        unknown == null ? OwnerEvidence.EXISTING : OwnerEvidence.VERIFIED,
        chatSpaceId,
        studioSessionDigest,
        studioOrigin,
        ideOrigin,
        subjectPublicKey);
  }

  private static void requireOpenResult(
      IdeOpenAdmission.Request admission, IdeViewSnapshotStore.View view) {
    if (!view.browserSessionId().equals(admission.browserSessionId())) {
      throw IdeProtocol.viewOwnedByOther();
    }
    ConnectionIdentity connection = admission.identity();
    UUID claimId = admission.claimId();
    if (admission.intent() instanceof IdeOpenIntent.Recover recover) {
      connection = recover.originalConnection();
      claimId = recover.originalClaimId();
      if (recover.expectedBindingEpoch() != null
          && view.bindingEpoch() != recover.expectedBindingEpoch()) {
        throw IdeProtocol.staleBinding("IDE binding no longer has the expected epoch");
      }
    } else if (admission.intent() instanceof IdeOpenIntent.Resume resume
        && view.bindingEpoch() <= resume.expectedBindingEpoch()) {
      throw IdeProtocol.staleBinding("IDE binding has not advanced beyond the resumed epoch");
    }
    if (!view.eventNodeId().equals(connection.eventNodeId())
        || !view.connectionId().equals(connection.connectionId())
        || !view.claimId().equals(claimId)) {
      throw IdeProtocol.staleBinding("daemon returned a different IDE binding for this claim");
    }
    if (view.state() != IdeViewState.OPEN) {
      throw IdeProtocol.staleBinding("IDE binding is no longer open");
    }
  }

  /** 所有开窗结果都确认权威绑定；RECOVER 的新连接许可不证明原绑定的用户。 */
  private EnvironmentIdeViewDTO publishOpen(
      IdeOpenAdmission.Request admission,
      DaemonConnectionIdentity identity,
      IdeViewSnapshotStore.View view,
      OwnerEvidence evidence,
      UUID chatSpaceId,
      StudioSessionDigest studioSessionDigest,
      String studioOrigin,
      String ideOrigin,
      String subjectPublicKey) {
    bindings.requireKnownUserIfPresent(admission.userId(), identity, view.viewId());
    requireOpenResult(admission, view);
    IdeBindings.requireSameScope(view, chatSpaceId);
    UUID userId = admission.userId();
    view = bindings.confirmUser(identity, view, userId, evidence);
    boolean requiresResume =
        !admission.identity().eventNodeId().equals(view.eventNodeId())
            || !admission.identity().connectionId().equals(view.connectionId());
    if (!chatSpaceAccess.canUseEnv(userId, identity.environmentId().value(), view.chatSpaceId())) {
      revokeAccess(identity, view);
      throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
    }
    EnvironmentIdeViewDTO dto = IdeProtocol.toDto(identity, view);
    dto.setRequiresResume(requiresResume);
    if (requiresResume) {
      return dto;
    }
    if (view.bindingReleased()) {
      throw IdeProtocol.staleBinding("IDE view binding has been released");
    }
    if (ideDataGrants != null) {
      if (subjectPublicKey == null) {
        throw DomainException.unavailable(
            "IDE_GRANT_UNAVAILABLE", "claimed browser-use registration has no subject key");
      }
      IdeDataGrantService.Target target =
          ideDataGrants.issue(
              identity,
              userId,
              UUID.nameUUIDFromBytes(HexFormat.of().parseHex(studioSessionDigest.value())),
              view.viewId(),
              view.bindingEpoch(),
              subjectPublicKey);
      dto.setDaemonPublicKey(target.daemonPublicKey());
      dto.setP2p(target.p2p());
    }
    // The ticket store is owner-local; its bearer token carries no Studio credential.
    Instant expiresAt = Instant.now().plus(OneTimeTicketStore.DEFAULT_TTL);
    String ticket =
        bootstrapTickets.issue(
            identity,
            view.viewId().toString(),
            view.bindingEpoch(),
            view.workspacePath(),
            userId,
            chatSpaceId,
            studioSessionDigest,
            studioOrigin,
            ideOrigin);
    dto.setEntryExpiresAt(expiresAt);
    dto.setEntryUrl(
        ideOrigin
            + IdeGatewayConstants.ROUTE_PREFIX
            + identity.environmentId()
            + "/"
            + view.viewId()
            + IdeGatewayConstants.BOOTSTRAP_ENDPOINT
            + "?token="
            + ticket);
    return dto;
  }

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

  public void focusTerminal(
      EnvironmentId environmentId,
      String viewId,
      EnvironmentIdeViewBindingDTO request,
      StudioPrincipal principal) {
    boundAction(environmentId, viewId, request, principal, IdeAction.FOCUS_TERMINAL);
  }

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
    StorageBlob blob =
        sessionBlobAccess.requireChatSpaceActiveBlob(
            requiredPrincipal.userId(), parsedSessionId, parsedResourceId);
    requireSupportedAttachmentType(blob.getMediaType());
    byte[] bytes =
        blobContentService.withBlobStream(
            parsedResourceId,
            ReadDeadline.after(ATTACHMENT_READ_TIMEOUT),
            IdeViewService::readAttachmentBytes);
    String text = decodeAttachment(bytes);
    IdeViewSnapshotStore.Snapshot currentSnapshot =
        snapshotBoundary.refresh(environmentId, binding.identity());
    requireCurrentView(currentSnapshot, binding.view(), parsedViewId, browserSessionId);
    Binding currentBinding =
        requireAuthorizedBinding(
            environmentId,
            parsedViewId,
            browserSessionId,
            bindingEpoch,
            request.getExpectedDaemonInstanceId(),
            requiredPrincipal.userId());
    sessionBlobAccess.requireChatSpaceActiveBlob(
        requiredPrincipal.userId(), parsedSessionId, parsedResourceId);
    IdeCommand command =
        bindingCommand(
                IdeAction.OPEN_ATTACHMENT,
                parsedViewId,
                browserSessionId,
                bindingEpoch,
                currentBinding)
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
        bindings.evictGoneView(binding.identity(), binding.view());
        revokeExactBinding(binding.identity(), parsedViewId, bindingEpoch);
        if (ideDataGrants != null) {
          ideDataGrants.revokeView(binding.identity(), parsedViewId, bindingEpoch);
        }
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
    }
    revokeExactBinding(binding.identity(), parsedViewId, bindingEpoch);
    if (ideDataGrants != null) {
      ideDataGrants.revokeView(binding.identity(), parsedViewId, bindingEpoch);
    }
  }

  IdeViewSnapshotStore.Snapshot leaseSnapshot(DaemonConnectionIdentity identity) {
    snapshotBoundary.requireCurrentGeneration(identity);
    return snapshotBoundary.refresh(identity.environmentId(), identity);
  }

  /** owner 的当前视图快照；不创建视图，也不续租。 */
  public EnvironmentIdeViewsDTO listViews(EnvironmentId environmentId) {
    Objects.requireNonNull(environmentId, "environmentId");
    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    IdeViewSnapshotStore.Snapshot snapshot = snapshotBoundary.refresh(environmentId, identity);
    return IdeProtocol.toViews(identity, snapshot);
  }

  /** 只列出本账号已确认的绑定；未知窗口留给既有开窗和租约证明流程，不在请求里逐个查询。 */
  public List<EnvironmentIdeManagedWindowDTO> listManagedWindows(
      EnvironmentId environmentId, UUID userId) {
    Objects.requireNonNull(userId, "userId");
    DaemonConnectionIdentity identity = bindings.requireReady(environmentId);
    IdeViewSnapshotStore.Snapshot snapshot = snapshotBoundary.refresh(environmentId, identity);
    List<EnvironmentIdeManagedWindowDTO> windows =
        snapshot.views().stream()
            .filter(
                view ->
                    userId.equals(bindings.boundUser(identity, view.viewId(), view.bindingEpoch())))
            .filter(
                view ->
                    chatSpaceAccess.canUseEnv(userId, environmentId.value(), view.chatSpaceId()))
            .map(IdeProtocol::toManagedWindow)
            .toList();
    snapshotBoundary.requireCurrentGeneration(identity);
    return windows;
  }

  private void requireEnvironmentUse(UUID userId, EnvironmentId environmentId, UUID chatSpaceId) {
    if (!chatSpaceAccess.canUseEnv(userId, environmentId.value(), chatSpaceId)) {
      throw DomainException.notFoundReason("RESOURCE_NOT_FOUND", "Resource not found");
    }
  }

  private Binding requireAuthorizedBinding(
      EnvironmentId environmentId,
      UUID viewId,
      UUID browserSessionId,
      long bindingEpoch,
      String expectedDaemonInstanceId,
      UUID userId) {
    Binding binding =
        bindings.requireBinding(
            environmentId,
            viewId,
            browserSessionId,
            bindingEpoch,
            expectedDaemonInstanceId,
            userId);
    requireEnvironmentUse(userId, environmentId, binding.view().chatSpaceId());
    return binding;
  }

  void releaseConnection(EnvironmentId environmentId, ConnectionIdentity connection) {
    IdeRequest offered;
    IdeCommand command;
    DaemonConnectionIdentity identity;
    synchronized (bindingOfferLock(environmentId, connection)) {
      identity = transport.connectionIdentity(environmentId).orElse(null);
      if (identity == null) {
        return;
      }
      command =
          IdeCommand.newBuilder()
              .setAction(IdeAction.RELEASE_CONNECTION)
              .setEventNodeId(connection.eventNodeId().toString())
              .setConnectionId(connection.connectionId().toString())
              .setExpectedDaemonInstanceId(identity.daemonInstanceId())
              .build();
      offered = caller.offer(environmentId, command);
    }
    acceptLifecycleResult(identity, caller.await(offered, command));
  }

  void revokeAccess(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {
    snapshotBoundary.requireCurrentGeneration(identity);
    if (ideDataGrants != null) {
      ideDataGrants.revokeView(identity, view.viewId(), view.bindingEpoch());
    }
    revokeExactBinding(identity, view.viewId(), view.bindingEpoch());
    var command =
        IdeCommand.newBuilder()
            .setAction(IdeAction.REVOKE_VIEW_ACCESS)
            .setViewId(view.viewId().toString())
            .setBrowserSessionId(view.browserSessionId().toString())
            .setBindingEpoch(view.bindingEpoch())
            .setExpectedDaemonInstanceId(identity.daemonInstanceId())
            .build();
    acceptLifecycleResult(identity, caller.callConfirmed(identity.environmentId(), command));
  }

  private void acceptLifecycleResult(DaemonConnectionIdentity identity, IdeCall result) {
    if (!identity.equals(result.identity())) {
      throw IdeProtocol.staleBinding("IDE result belongs to a replaced daemon instance");
    }
    if (!result.reply().getOk()) {
      snapshotBoundary.acceptFailureSnapshot(result);
      throw IdeProtocol.rejection(result.reply());
    }
    snapshotBoundary.requireReplySnapshot(result);
  }

  boolean isCurrentOpenBinding(DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view) {
    return transport
            .connectionIdentity(identity.environmentId())
            .filter(identity::equals)
            .isPresent()
        && snapshotBoundary
            .cachedView(identity, view.viewId())
            .filter(
                current ->
                    current.state() == IdeViewState.OPEN
                        && current.bindingReleased() == view.bindingReleased()
                        && IdeSnapshots.sameBinding(current, view))
            .isPresent();
  }

  private Object bindingOfferLock(EnvironmentId environment, ConnectionIdentity connection) {
    return bindingOffers.get(
        Math.floorMod(Objects.hash(environment, connection), bindingOffers.size()));
  }

  UUID boundUser(DaemonConnectionIdentity identity, UUID viewId, long epoch) {
    return bindings.boundUser(identity, viewId, epoch);
  }

  IdeViewSnapshotStore.View confirmProvenUser(
      DaemonConnectionIdentity identity, IdeViewSnapshotStore.View view, UUID userId) {
    return bindings.confirmUser(identity, view, userId, OwnerEvidence.VERIFIED);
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
