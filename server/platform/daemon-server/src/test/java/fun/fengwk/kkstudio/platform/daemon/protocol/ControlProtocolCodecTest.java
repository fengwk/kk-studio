package fun.fengwk.kkstudio.platform.daemon.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateCommand;
import fun.fengwk.kkstudio.platform.daemon.DaemonUpdateProgress;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 控制消息的 binary golden 与应用层边界测试。 */
class ControlProtocolCodecTest {

  /** 新 IDE 动作和 chatSpaceId 的作用域必须在 binary codec 边界保持一致。 */
  @Test
  void validatesReleaseRevokeAndChatSpaceWireShapes() {
    Envelope command =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-command.bin"));
    IdeCommand open = command.getIdeCommand();

    Envelope release =
        command.toBuilder()
            .setIdeCommand(
                IdeCommand.newBuilder()
                    .setAction(IdeAction.RELEASE_CONNECTION)
                    .setEventNodeId(open.getEventNodeId())
                    .setConnectionId(open.getConnectionId())
                    .setExpectedDaemonInstanceId(open.getExpectedDaemonInstanceId()))
            .build();
    assertEquals(
        release, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(release)));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                release.toBuilder()
                    .setIdeCommand(release.getIdeCommand().toBuilder().setViewId(open.getViewId()))
                    .build()));

    Envelope revoke =
        command.toBuilder()
            .setIdeCommand(
                IdeCommand.newBuilder()
                    .setAction(IdeAction.REVOKE_VIEW_ACCESS)
                    .setViewId(open.getViewId())
                    .setBrowserSessionId(open.getBrowserSessionId())
                    .setBindingEpoch(1)
                    .setExpectedDaemonInstanceId(open.getExpectedDaemonInstanceId()))
            .build();
    assertEquals(
        revoke, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(revoke)));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                revoke.toBuilder()
                    .setIdeCommand(revoke.getIdeCommand().toBuilder().clearBindingEpoch())
                    .build()));

    Envelope openWithScope =
        command.toBuilder().setIdeCommand(open.toBuilder().setChatSpaceId(9101L)).build();
    assertEquals(
        openWithScope,
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(openWithScope)));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                openWithScope.toBuilder()
                    .setIdeCommand(openWithScope.getIdeCommand().toBuilder().setChatSpaceId(0L))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                revoke.toBuilder()
                    .setIdeCommand(revoke.getIdeCommand().toBuilder().setChatSpaceId(9101L))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        IdeCommand.newBuilder()
                            .setAction(IdeAction.LIST_VIEWS)
                            .setChatSpaceId(9101L))
                    .build()));

    Envelope result =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-result.bin"));
    IdeViewSummary view = result.getIdeResult().getViews(0);
    Envelope scopedSnapshot =
        result.toBuilder()
            .setIdeResult(
                result.getIdeResult().toBuilder()
                    .setViews(0, view.toBuilder().setChatSpaceId(9101L)))
            .build();
    assertEquals(
        scopedSnapshot,
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(scopedSnapshot)));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                scopedSnapshot.toBuilder()
                    .setIdeResult(
                        scopedSnapshot.getIdeResult().toBuilder()
                            .setViews(0, view.toBuilder().setChatSpaceId(0L)))
                    .build()));
  }

  /** v4 冻结 OPEN 的 expected 条件与 IDE 快照修订/排序，失败回执可附只读快照。 */
  @Test
  void validatesIdeV4BindingAndSnapshotContract() {
    Envelope command =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-command.bin"));
    IdeCommand open = command.getIdeCommand();
    assertEquals("22222222-2222-4222-8222-222222222222", open.getBrowserSessionId());
    assertEquals(ControlProtocolFixtures.DAEMON_INSTANCE_ID, open.getExpectedDaemonInstanceId());
    assertEquals(0L, open.getExpectedBindingEpoch());

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(open.toBuilder().clearExpectedBindingEpoch())
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(open.toBuilder().setExpectedBindingEpoch(1))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        open.toBuilder().setMode(IdeOpenMode.RESUME).setExpectedBindingEpoch(0))
                    .build()));

    ControlProtocolCodec.encodeBinary(
        command.toBuilder()
            .setIdeCommand(
                IdeCommand.newBuilder()
                    .setAction(IdeAction.CHANGE_DIRECTORY)
                    .setViewId(open.getViewId())
                    .setBrowserSessionId(open.getBrowserSessionId())
                    .setBindingEpoch(1)
                    .setExpectedDaemonInstanceId(open.getExpectedDaemonInstanceId())
                    .setDirectory("/work"))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        IdeCommand.newBuilder()
                            .setAction(IdeAction.CHANGE_DIRECTORY)
                            .setViewId(open.getViewId())
                            .setBrowserSessionId(open.getBrowserSessionId())
                            .setBindingEpoch(1)
                            .setDirectory("/work"))
                    .build()));

    Envelope result =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-result.bin"));
    IdeViewSummary view = result.getIdeResult().getViews(0);
    ControlProtocolCodec.encodeBinary(
        result.toBuilder().setIdeResult(IdeResult.newBuilder().setOk(true).setRevision(0)).build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(IdeResult.newBuilder().setOk(true).addViews(view))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(
                        IdeResult.newBuilder()
                            .setOk(true)
                            .setRevision(3)
                            .addViews(
                                view.toBuilder()
                                    .setViewId("9".repeat(8) + "-1111-4111-8111-111111111111"))
                            .addViews(view))
                    .build()));
    ControlProtocolCodec.encodeBinary(
        result.toBuilder()
            .setIdeResult(
                IdeResult.newBuilder()
                    .setOk(false)
                    .setCode("VIEW_GONE")
                    .setMessage("gone")
                    .setRevision(3)
                    .addViews(view))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(
                        IdeResult.newBuilder()
                            .setOk(false)
                            .setCode("VIEW_GONE")
                            .setMessage("gone")
                            .setRevision(2)
                            .setBrowserSessionId(open.getBrowserSessionId()))
                    .build()));
  }

  @Test
  void validatesIdeFailureSnapshotWithoutRequiringViewState() {
    Envelope envelope =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-result.bin"));
    IdeViewSummary view = envelope.getIdeResult().getViews(0);
    IdeResult failure =
        IdeResult.newBuilder().setOk(false).setCode("VIEW_GONE").setMessage("gone").build();
    for (var valid : List.of(failure, failure.toBuilder().setRevision(0).build())) {
      var reply = envelope.toBuilder().setIdeResult(valid).build();
      assertEquals(
          reply, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(reply)));
    }
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        failure.toBuilder()
                            .setRevision(view.getBindingEpoch())
                            .addViews(view)
                            .addViews(view))
                    .build()));
  }

  /** 快照 summary 的 epoch 不得超前 revision；top 完整绑定与快照 summary 必须同源，简单无快照回执保持可用。 */
  @Test
  void validatesIdeSnapshotRevisionAndTopBindingInvariants() {
    Envelope envelope =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-result.bin"));
    IdeResult bound = envelope.getIdeResult();
    IdeViewSummary view = bound.getViews(0);

    ControlProtocolCodec.encodeBinary(
        envelope.toBuilder()
            .setIdeResult(bound.toBuilder().setRevision(bound.getRevision() + 1))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(bound.toBuilder().setRevision(bound.getBindingEpoch() - 1))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        IdeResult.newBuilder()
                            .setOk(false)
                            .setCode("VIEW_GONE")
                            .setMessage("gone")
                            .setRevision(bound.getBindingEpoch() - 1)
                            .addViews(view))
                    .build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder().setIdeResult(bound.toBuilder().clearViews()).build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        bound.toBuilder().setViewId("9".repeat(8) + "-1111-4111-8111-111111111111"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        bound.toBuilder()
                            .setBrowserSessionId("9".repeat(8) + "-1111-4111-8111-111111111111"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        bound.toBuilder()
                            .setEventNodeId("9".repeat(8) + "-1111-4111-8111-111111111111"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        bound.toBuilder()
                            .setConnectionId("9".repeat(8) + "-1111-4111-8111-111111111111"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(
                        bound.toBuilder()
                            .setClaimId("9".repeat(8) + "-1111-4111-8111-111111111111"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(bound.toBuilder().setDirectory("/other"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(bound.toBuilder().setWorkspacePath("/other"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                envelope.toBuilder()
                    .setIdeResult(bound.toBuilder().setBindingEpoch(bound.getBindingEpoch() - 1))
                    .build()));

    // COLLAPSE_MOBILE 等既有简单回执不携带快照，不能被新不变量误拒绝。
    ControlProtocolCodec.encodeBinary(
        envelope.toBuilder()
            .setIdeResult(IdeResult.newBuilder().setOk(true).setViewId(view.getViewId()))
            .build());
  }

  /** 零根绑定与移动端命令字段边界：directory 可缺省，workspacePath 与 epoch 永远必备。 */
  @Test
  void validatesMobileLayoutCommandsAndZeroRootBindings() {
    Envelope command =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-command.bin"));
    IdeCommand mobile =
        IdeCommand.newBuilder()
            .setAction(IdeAction.COLLAPSE_MOBILE)
            .setViewId(command.getIdeCommand().getViewId())
            .setBrowserSessionId(command.getIdeCommand().getBrowserSessionId())
            .setBindingEpoch(1)
            .setExpectedDaemonInstanceId(ControlProtocolFixtures.DAEMON_INSTANCE_ID)
            .build();
    ControlProtocolCodec.encodeBinary(command.toBuilder().setIdeCommand(mobile).build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder().setIdeCommand(mobile.toBuilder().setDirectory("/x")).build()));

    Envelope result =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-result.bin"));
    IdeResult bound = result.getIdeResult();
    IdeResult zeroRoot =
        bound.toBuilder()
            .clearDirectory()
            .setViews(0, bound.getViews(0).toBuilder().clearDirectory().build())
            .build();
    ControlProtocolCodec.decodeBinary(
        ControlProtocolCodec.encodeBinary(result.toBuilder().setIdeResult(zeroRoot).build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder().setIdeResult(bound.toBuilder().clearWorkspacePath()).build()),
        "workspacePath stays mandatory for every binding");
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder().setIdeResult(zeroRoot.toBuilder().setDirectory("/dir")).build()),
        "a one-sided directory cannot describe a zero-root snapshot view");
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(
                        bound.toBuilder()
                            .setViews(0, bound.getViews(0).toBuilder().clearDirectory().build()))
                    .build()),
        "a zero-root summary cannot match a directory-bearing top-level binding");
  }

  /** 各类消息的非法枚举、缺失必填和越界都拒绝，合法边界可以编码。 */
  @Test
  void validatesMessageBoundaries() {
    Envelope settings =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.goldenUnchecked("settings.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                settings.toBuilder()
                    .setInvocationId(ControlProtocolFixtures.INVOCATION_ID)
                    .build()));
    Envelope ready =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.goldenUnchecked("ready.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ready.toBuilder()
                    .setReady(
                        ready.getReady().toBuilder()
                            .setHostInfo(
                                ready.getReady().getHostInfo().toBuilder()
                                    .setOperatingSystem(
                                        OperatingSystem.OPERATING_SYSTEM_UNSPECIFIED)))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ready.toBuilder()
                    .setReady(ready.getReady().toBuilder().setDaemonVersion("other"))
                    .build()));

    Envelope heartbeat =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.goldenUnchecked("heartbeat.bin"));
    assertDoesNotThrow(() -> ControlProtocolCodec.encodeBinary(heartbeat));

    Envelope started =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.goldenUnchecked("started.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                started.toBuilder()
                    .setStarted(started.getStarted().toBuilder().setReplayed(false))
                    .build()));

    Envelope progress =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.goldenUnchecked("progress.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                progress.toBuilder()
                    .setProgress(
                        progress.getProgress().toBuilder()
                            .setResult(
                                progress.getProgress().getResult().toBuilder()
                                    .addContents(
                                        ControlProtocolFixtures.resource(
                                            9105L, "text/plain", null, 0, "b".repeat(64), null))))
                    .build()));

    Envelope ticket =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("upload-ticket.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ticket.toBuilder()
                    .setResourceUploadTicket(
                        ticket.getResourceUploadTicket().toBuilder()
                            .setState(TicketState.TICKET_STATE_UNSPECIFIED))
                    .build()));
    Envelope readyTicket =
        ticket.toBuilder()
            .setResourceUploadTicket(
                ResourceUploadTicket.newBuilder()
                    .setTransferId(ticket.getResourceUploadTicket().getTransferId())
                    .setState(TicketState.TICKET_READY)
                    .setUploadId(ticket.getResourceUploadTicket().getUploadId()))
            .build();
    ControlProtocolCodec.encodeBinary(readyTicket);
    Envelope failedTicket =
        ticket.toBuilder()
            .setResourceUploadTicket(
                ResourceUploadTicket.newBuilder()
                    .setTransferId(ticket.getResourceUploadTicket().getTransferId())
                    .setState(TicketState.TICKET_FAILED)
                    .setMessage("nope"))
            .build();
    ControlProtocolCodec.encodeBinary(failedTicket);

    Envelope command =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-command.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        command.getIdeCommand().toBuilder()
                            .setAction(IdeAction.LIST_VIEWS)
                            .setDirectory("/x"))
                    .build()));
    ControlProtocolCodec.encodeBinary(
        command.toBuilder()
            .setIdeCommand(
                IdeCommand.newBuilder()
                    .setAction(IdeAction.CHANGE_DIRECTORY)
                    .setViewId(command.getIdeCommand().getViewId())
                    .setBrowserSessionId(command.getIdeCommand().getBrowserSessionId())
                    .setBindingEpoch(1)
                    .setExpectedDaemonInstanceId(ControlProtocolFixtures.DAEMON_INSTANCE_ID)
                    .setDirectory("/work"))
            .build());
    ControlProtocolCodec.encodeBinary(
        command.toBuilder()
            .setIdeCommand(
                IdeCommand.newBuilder()
                    .setAction(IdeAction.CLOSE_VIEW)
                    .setViewId(command.getIdeCommand().getViewId())
                    .setBrowserSessionId(command.getIdeCommand().getBrowserSessionId())
                    .setBindingEpoch(1)
                    .setExpectedDaemonInstanceId(ControlProtocolFixtures.DAEMON_INSTANCE_ID)
                    .setDiscard(true))
            .build());

    Envelope result =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("ide-result.bin"));
    ControlProtocolCodec.encodeBinary(
        result.toBuilder()
            .setIdeResult(IdeResult.newBuilder().setOk(false).setCode("BUSY").setMessage("later"))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(
                        IdeResult.newBuilder().setOk(false).setCode("busy").setMessage("later"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder().setIdeResult(IdeResult.newBuilder().setOk(true)).build()));

    Envelope update =
        Envelope.newBuilder()
            .setMessageType(MessageType.UPDATE)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setUpdate(
                Update.newBuilder()
                    .setOperationId("11111111-1111-1111-1111-111111111111")
                    .setTargetVersion("1.0.9"))
            .build();
    assertEquals(
        update, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(update)));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                update.toBuilder()
                    .setUpdate(update.getUpdate().toBuilder().setTargetVersion("bad version"))
                    .build()));
    Envelope updateResult =
        ControlProtocolCodec.decodeBinary(
            ControlProtocolFixtures.goldenUnchecked("update-result.bin"));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                updateResult.toBuilder()
                    .setUpdateResult(
                        updateResult.getUpdateResult().toBuilder()
                            .setPhase(UpdatePhase.UPDATE_PHASE_UNSPECIFIED))
                    .build()));
    ControlProtocolCodec.encodeBinary(
        updateResult.toBuilder()
            .setUpdateResult(updateResult.getUpdateResult().toBuilder().setMessage("prepared"))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                updateResult.toBuilder()
                    .setUpdateResult(updateResult.getUpdateResult().toBuilder().setMessage("bad\n"))
                    .build()));

    IdeCommand open = command.getIdeCommand();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(open.toBuilder().setAction(IdeAction.IDE_ACTION_UNSPECIFIED))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder().setIdeCommand(open.toBuilder().setBindingEpoch(1)).build()));
    ControlProtocolCodec.encodeBinary(
        command.toBuilder()
            .setIdeCommand(
                IdeCommand.newBuilder()
                    .setAction(IdeAction.COLLAPSE_MOBILE)
                    .setViewId(open.getViewId())
                    .setBrowserSessionId(open.getBrowserSessionId())
                    .setBindingEpoch(1)
                    .setExpectedDaemonInstanceId(ControlProtocolFixtures.DAEMON_INSTANCE_ID))
            .build());
    // 未声明的枚举值必须被拒绝，即使其它字段形状与 bound 动作一致。
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        IdeCommand.newBuilder()
                            .setActionValue(999)
                            .setViewId(open.getViewId())
                            .setBrowserSessionId(open.getBrowserSessionId())
                            .setBindingEpoch(1))
                    .build()),
        "undeclared action value 999 must be rejected");
    ControlProtocolCodec.encodeBinary(
        command.toBuilder()
            .setIdeCommand(IdeCommand.newBuilder().setAction(IdeAction.LIST_VIEWS))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        IdeCommand.newBuilder()
                            .setAction(IdeAction.CHANGE_DIRECTORY)
                            .setViewId(open.getViewId())
                            .setBrowserSessionId(open.getBrowserSessionId())
                            .setBindingEpoch(1)
                            .setDiscard(true)
                            .setDirectory("/work"))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                command.toBuilder()
                    .setIdeCommand(
                        IdeCommand.newBuilder()
                            .setAction(IdeAction.CLOSE_VIEW)
                            .setViewId(open.getViewId())
                            .setBrowserSessionId(open.getBrowserSessionId())
                            .setBindingEpoch(1))
                    .build()));

    IdeViewSummary view = result.getIdeResult().getViews(0);
    ControlProtocolCodec.encodeBinary(
        result.toBuilder()
            .setIdeResult(
                IdeResult.newBuilder()
                    .setOk(true)
                    .setViewId(view.getViewId())
                    .setBrowserSessionId(view.getBrowserSessionId())
                    .setEventNodeId(view.getEventNodeId())
                    .setConnectionId(view.getConnectionId())
                    .setClaimId(view.getClaimId())
                    .setBindingEpoch(view.getBindingEpoch())
                    .setDirectory(view.getDirectory())
                    .setWorkspacePath(view.getWorkspacePath()))
            .build());
    // 零根绑定回执：directory 缺省，workspacePath 与 epoch 仍是必备事实。
    ControlProtocolCodec.encodeBinary(
        result.toBuilder()
            .setIdeResult(
                IdeResult.newBuilder()
                    .setOk(true)
                    .setViewId(view.getViewId())
                    .setBrowserSessionId(view.getBrowserSessionId())
                    .setEventNodeId(view.getEventNodeId())
                    .setConnectionId(view.getConnectionId())
                    .setClaimId(view.getClaimId())
                    .setBindingEpoch(view.getBindingEpoch())
                    .setWorkspacePath(view.getWorkspacePath()))
            .build());
    ControlProtocolCodec.encodeBinary(
        result.toBuilder()
            .setIdeResult(IdeResult.newBuilder().setOk(true).setViewId(view.getViewId()))
            .build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder().setIdeResult(IdeResult.newBuilder()).build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(
                        result.getIdeResult().toBuilder()
                            .addViews(view.toBuilder().setViewId(view.getViewId())))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(
                        IdeResult.newBuilder()
                            .setOk(false)
                            .setCode("BUSY")
                            .setViewId(view.getViewId()))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                result.toBuilder()
                    .setIdeResult(result.getIdeResult().toBuilder().setMessage("extra"))
                    .build()));

    Envelope error =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.goldenUnchecked("error.bin"));
    assertEquals("retry", error.getError().getMessage());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                error.toBuilder().setError(error.getError().toBuilder().setMessage("")).build()));

    assertThrows(ControlProtocolException.class, () -> ControlProtocolValidator.validate(null));
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.decodeBinary(new byte[0]));
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.decodeBinary(new byte[] {0x0a}));
  }

  /** EXECUTION_CALL/RESULT 与 optional INVOKE 身份按 Go validator 契约校验。 */
  @Test
  void validatesExecutionWireMessagesAndOptionalInvokeIdentity() {
    assertDoesNotThrow(
        () -> ControlProtocolValidator.validate(ControlProtocolFixtures.executionCallEnvelope()));
    assertDoesNotThrow(
        () -> ControlProtocolValidator.validate(ControlProtocolFixtures.executionResultEnvelope()));

    Envelope call = ControlProtocolFixtures.executionCallEnvelope();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                call.toBuilder()
                    .setExecutionCall(call.getExecutionCall().toBuilder().setOperation(" "))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                call.toBuilder()
                    .setExecutionCall(call.getExecutionCall().toBuilder().clearExecution())
                    .build()));

    Envelope result = ControlProtocolFixtures.executionResultEnvelope();
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolValidator.validate(result.toBuilder().setInvocationId("").build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                result.toBuilder()
                    .setExecutionResult(ExecutionResult.getDefaultInstance())
                    .build()));

    Envelope invoke = ControlProtocolFixtures.invokeEnvelope();
    Envelope numericInvoke =
        invoke.toBuilder().setInvocationId(ControlProtocolFixtures.EXECUTION_ID.toString()).build();
    Invoke scoped =
        invoke.getInvoke().toBuilder()
            .setCapabilityId("process.exec")
            .clearExpectedFile()
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(ControlProtocolFixtures.EXECUTION_ID)
                    .setControlId(ControlProtocolFixtures.CONTROL_ID)
                    .setCwd(ControlProtocolFixtures.CWD))
            .build();
    for (String invalidId :
        List.of(
            ControlProtocolFixtures.INVOCATION_ID,
            "01",
            "0",
            "9223372036854775808",
            "9007199254740994")) {
      assertThrows(
          ControlProtocolException.class,
          () ->
              ControlProtocolValidator.validate(
                  invoke.toBuilder().setInvocationId(invalidId).setInvoke(scoped).build()));
    }
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(numericInvoke.toBuilder().setInvoke(scoped).build()));
    assertDoesNotThrow(
        () ->
            ControlProtocolValidator.validate(
                numericInvoke.toBuilder()
                    .setInvoke(
                        scoped.toBuilder()
                            .setExecution(
                                scoped.getExecution().toBuilder().setCwd("C:\\workspace\\project")))
                    .build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                numericInvoke.toBuilder()
                    .setInvoke(
                        scoped.toBuilder().setExecution(ExecutionIdentity.getDefaultInstance()))
                    .build()));
  }

  /** Java 构造结果必须与共享 Go golden 逐字节一致。 */
  @Test
  void encodesFixtureMessagesToSharedGolden() throws IOException {
    Envelope settings =
        Envelope.newBuilder()
            .setMessageType(MessageType.SETTINGS)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setSettings(Settings.getDefaultInstance())
            .build();
    assertArrayEquals(
        ControlProtocolFixtures.golden("settings.bin"),
        ControlProtocolCodec.encodeBinary(settings));
    Envelope environmentConfig =
        Envelope.newBuilder()
            .setMessageType(MessageType.ENVIRONMENT_CONFIG)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setEnvironmentConfig(
                EnvironmentConfig.newBuilder()
                    .setVersion(4)
                    .setConfig(
                        DaemonConfiguration.newBuilder()
                            .setBashExecutable("/usr/bin/bash")
                            .setProxyUrl("http://127.0.0.1:7890")))
            .build();
    assertArrayEquals(
        ControlProtocolFixtures.golden("environment-config.bin"),
        ControlProtocolCodec.encodeBinary(environmentConfig));
    assertArrayEquals(
        ControlProtocolFixtures.golden("invoke.bin"),
        ControlProtocolCodec.encodeBinary(ControlProtocolFixtures.invokeEnvelope()));
    assertArrayEquals(
        ControlProtocolFixtures.golden("execution-call.bin"),
        ControlProtocolCodec.encodeBinary(ControlProtocolFixtures.executionCallEnvelope()));
    assertArrayEquals(
        ControlProtocolFixtures.golden("execution-result.bin"),
        ControlProtocolCodec.encodeBinary(ControlProtocolFixtures.executionResultEnvelope()));
    assertArrayEquals(
        ControlProtocolFixtures.golden("completed.bin"),
        ControlProtocolCodec.encodeBinary(ControlProtocolFixtures.completedEnvelope()));
    assertArrayEquals(
        ControlProtocolFixtures.golden("execution-exited.bin"),
        ControlProtocolCodec.encodeBinary(ControlProtocolFixtures.executionExitedEnvelope()));
    DaemonUpdateCommand command =
        new DaemonUpdateCommand("88888888-8888-4888-8888-888888888888", "1.2.3");
    Envelope update =
        Envelope.newBuilder()
            .setMessageType(MessageType.UPDATE)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID)
            .setUpdate(
                Update.newBuilder()
                    .setOperationId(command.operationId())
                    .setTargetVersion(command.targetVersion())
                    .build())
            .build();
    assertArrayEquals(
        ControlProtocolFixtures.golden("update.bin"), ControlProtocolCodec.encodeBinary(update));
  }

  /** 共享 golden 解码后重新编码必须逐字节相同，裸消息和帧路径都要覆盖。 */
  @Test
  void roundtripsSharedGoldenByteForByte() throws IOException {
    for (String name : ControlProtocolFixtures.GOLDEN_NAMES) {
      byte[] golden = ControlProtocolFixtures.golden(name);
      assertArrayEquals(
          golden, ControlProtocolCodec.encodeBinary(ControlProtocolCodec.decodeBinary(golden)));
      byte[] framed = ControlProtocolCodec.encodeFrame(ControlProtocolCodec.decodeBinary(golden));
      assertArrayEquals(
          golden,
          ControlProtocolCodec.encodeBinary(
              ControlProtocolCodec.decodeBinary(
                  Arrays.copyOfRange(framed, Integer.BYTES, framed.length))));
    }
  }

  /** opaque JSON 只校验、不重序列化：指数、高精度小数和 -0 必须逐字保留。 */
  @Test
  void preservesOpaqueJsonText() throws IOException {
    Envelope invoke =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.golden("invoke.bin"));
    assertEquals(ControlProtocolFixtures.ARGUMENTS_JSON, invoke.getInvoke().getArgumentsJson());

    Envelope completed =
        ControlProtocolCodec.decodeBinary(ControlProtocolFixtures.golden("completed.bin"));
    CapabilityResult result = completed.getCompleted().getResult();
    assertEquals(ControlProtocolFixtures.DETAILS_JSON, result.getDetailsJson());
    assertEquals(ControlProtocolFixtures.JSON_CONTENT, result.getContents(1).getJson().getJson());
  }

  /** UPDATE 仅包含关联 ID 和版本，旧制品字段及其他未知字段均不得通过边界。 */
  @Test
  void validatesUpdateCommandAndRejectsUnknownFields() {
    DaemonUpdateCommand command =
        new DaemonUpdateCommand("11111111-1111-1111-1111-111111111111", "1.0.9");
    Update update =
        Update.newBuilder()
            .setOperationId(command.operationId())
            .setTargetVersion(command.targetVersion())
            .build();
    assertEquals(2, update.getAllFields().size());
    Envelope.Builder commandEnvelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.UPDATE)
            .setEnvironmentId(ControlProtocolFixtures.ENVIRONMENT_ID);
    ControlProtocolValidator.validate(commandEnvelope.setUpdate(update).build());
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                commandEnvelope.setUpdate(update.toBuilder().clearOperationId()).build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                commandEnvelope.setUpdate(update.toBuilder().setOperationId("bad")).build()));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolValidator.validate(
                commandEnvelope.setUpdate(update.toBuilder().clearTargetVersion()).build()));
    assertThrows(IllegalArgumentException.class, () -> new DaemonUpdateCommand("bad", "1.0.9"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DaemonUpdateCommand(command.operationId(), "bad version"));
    for (int fieldNumber : new int[] {3, 4, 100}) {
      UnknownFieldSet unknown =
          UnknownFieldSet.newBuilder()
              .addField(fieldNumber, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
              .build();
      Update invalid = update.toBuilder().mergeUnknownFields(unknown).build();
      Envelope envelope = commandEnvelope.setUpdate(invalid).build();
      assertThrows(
          ControlProtocolException.class, () -> ControlProtocolValidator.validate(envelope));
      assertThrows(
          ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(envelope));
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.decodeBinary(envelope.toByteArray()));
    }
  }

  /** 空 text 是合法业务值；present 与内容非空不是同一个约束。 */
  @Test
  void allowsEmptyTextContent() {
    ControlProtocolCodec.encodeBinary(ControlProtocolFixtures.completedEnvelopeWithText(""));
  }

  /** envelope、Invoke、Content 的未知 protobuf 字段都递归拒绝。 */
  @Test
  void rejectsUnknownFieldsRecursively() throws IOException {
    UnknownFieldSet unknown =
        UnknownFieldSet.newBuilder()
            .addField(100, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
            .build();

    Envelope envelopeUnknown =
        ControlProtocolFixtures.executionExitedEnvelope().toBuilder()
            .mergeUnknownFields(unknown)
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(envelopeUnknown));

    Envelope invokeUnknown =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setInvoke(
                ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
                    .mergeUnknownFields(unknown))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(invokeUnknown));

    Envelope completed = ControlProtocolFixtures.completedEnvelope();
    CapabilityResult result = completed.getCompleted().getResult();
    Content contentWithUnknown =
        result.getContents(0).toBuilder().mergeUnknownFields(unknown).build();
    CapabilityResult resultWithUnknown =
        result.toBuilder().setContents(0, contentWithUnknown).build();
    Envelope completedUnknown =
        completed.toBuilder()
            .setCompleted(completed.getCompleted().toBuilder().setResult(resultWithUnknown))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(completedUnknown));

    byte[] golden = ControlProtocolFixtures.golden("invoke.bin");
    byte[] withUnknown = new byte[golden.length + 3];
    System.arraycopy(golden, 0, withUnknown, 0, golden.length);
    withUnknown[golden.length] = (byte) 0xa0;
    withUnknown[golden.length + 1] = 0x06;
    withUnknown[golden.length + 2] = 0x01;
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.decodeBinary(withUnknown));
  }

  /** 嵌入 JSON 的重复 key、非法 JSON 和缺失必填都必须拒绝。 */
  @Test
  void rejectsInvalidJsonAndMissingRequiredFields() {
    Envelope duplicateKey =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setInvoke(
                ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
                    .setArgumentsJson("{\"a\":1,\"a\":2}"))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(duplicateKey));

    Envelope invalidJson =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setInvoke(
                ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
                    .setArgumentsJson("{\"a\":}"))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(invalidJson));

    Envelope missingCapabilityId =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setInvoke(Invoke.newBuilder().setArgumentsJson("{}").setTimeoutMillis(0))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(missingCapabilityId));
  }

  /** 安全整数、UTF-8 字节上限、媒体类型、SHA 和 UUID 都在应用层拒绝。 */
  @Test
  void rejectsOutOfRangeAndInvalidText() {
    Envelope unsafeTimeout =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setInvoke(
                ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
                    .setTimeoutMillis(DaemonUpdateProgress.MAX_SAFE_BYTE_COUNT + 1))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(unsafeTimeout));

    Envelope longName =
        ControlProtocolFixtures.completedEnvelope().toBuilder()
            .setCompleted(
                Completed.newBuilder()
                    .setResult(
                        CapabilityResult.newBuilder()
                            .setCallId(ControlProtocolFixtures.CALL_ID)
                            .setError(false)
                            .setDetailsJson("{}")
                            .addContents(
                                ControlProtocolFixtures.resource(
                                    9105L,
                                    "text/plain",
                                    "x".repeat(ResourceRef.MAX_NAME_UTF8_BYTES + 1),
                                    0,
                                    "b".repeat(64),
                                    null))))
            .build();
    assertThrows(ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(longName));

    Envelope badResource =
        ControlProtocolFixtures.completedEnvelope().toBuilder()
            .setCompleted(
                Completed.newBuilder()
                    .setResult(
                        CapabilityResult.newBuilder()
                            .setCallId(ControlProtocolFixtures.CALL_ID)
                            .setError(false)
                            .setDetailsJson("{}")
                            .addContents(
                                ControlProtocolFixtures.resource(
                                    0L, "TEXT/PLAIN", null, 0, "not-sha", null))))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(badResource));
  }

  /** messageType、payload 与 scope 必须相互匹配，且 envelope 必须是最新协议版本。 */
  @Test
  void rejectsProtocolAndScopeMismatches() {
    Envelope payloadMismatch =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setMessageType(MessageType.COMPLETED)
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(payloadMismatch));

    Envelope unspecified =
        ControlProtocolFixtures.invokeEnvelope().toBuilder()
            .setMessageType(MessageType.MESSAGE_TYPE_UNSPECIFIED)
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(unspecified));

    Envelope missingInvocation =
        ControlProtocolFixtures.invokeEnvelope().toBuilder().clearInvocationId().build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(missingInvocation));

    for (String malformedInvocationId :
        new String[] {
          "not-a-uuid",
          "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA",
          "{" + ControlProtocolFixtures.INVOCATION_ID + "}"
        }) {
      Envelope invalidInvocation =
          ControlProtocolFixtures.invokeEnvelope().toBuilder()
              .setInvocationId(malformedInvocationId)
              .build();
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.encodeBinary(invalidInvocation));
    }

    Envelope invalidEnvironment =
        ControlProtocolFixtures.invokeEnvelope().toBuilder().setEnvironmentId(0L).build();
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeBinary(invalidEnvironment));
  }

  /** 非法 UTF-8 wire、超过内容条数和空裸消息都在解析/长度边界拒绝。 */
  @Test
  void rejectsMalformedWireAndContentOverflow() {
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.decodeBinary(new byte[] {0x1a, 0x01, (byte) 0xff}));

    CapabilityResult.Builder result =
        CapabilityResult.newBuilder()
            .setCallId(ControlProtocolFixtures.CALL_ID)
            .setError(false)
            .setDetailsJson("{}");
    for (int index = 0; index <= EnvironmentCapabilityResult.MAX_CONTENT_ITEMS; index++) {
      result.addContents(ControlProtocolFixtures.text("x"));
    }
    Envelope tooManyContents =
        ControlProtocolFixtures.completedEnvelope().toBuilder()
            .setCompleted(Completed.newBuilder().setResult(result))
            .build();
    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(tooManyContents));

    assertThrows(
        ControlProtocolException.class, () -> ControlProtocolCodec.decodeBinary(new byte[0]));
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.decodeBinary(new byte[ControlFraming.MAX_MESSAGE_BYTES + 1]));
  }

  @Test
  void requiresDetailsBeforeMappingCompletedResult() {
    var frame = ControlProtocolFixtures.completedEnvelope().toBuilder();
    assertEquals(frame.build(), ControlProtocolCodec.decodeBinary(frame.build().toByteArray()));
    frame.getCompletedBuilder().getResultBuilder().clearDetailsJson();
    var error =
        assertThrows(
            ControlProtocolException.class,
            () -> ControlProtocolCodec.decodeBinary(frame.build().toByteArray()));
    assertEquals("completed.result.detailsJson is required", error.getMessage());
  }

  @Test
  void acceptsBoundedNonUuidUpdateResultId() {
    var frame =
        Envelope.newBuilder().setMessageType(MessageType.UPDATE_RESULT).setEnvironmentId(9102L);
    var result =
        frame
            .getUpdateResultBuilder()
            .setPhase(UpdatePhase.UPDATE_ACCEPTED)
            .setOperationId("x".repeat(256));
    assertEquals(
        frame.build(),
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(frame.build())));
    result.clearOperationId();
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.decodeBinary(frame.build().toByteArray()));
    for (String invalid : List.of(" ", "x".repeat(257))) {
      result.setOperationId(invalid);
      assertThrows(
          ControlProtocolException.class,
          () -> ControlProtocolCodec.decodeBinary(frame.build().toByteArray()));
    }
  }

  /** 结构缺字段、空 oneof body 和非法 capability/expectedFile 都必须拒绝。 */
  @Test
  void rejectsMissingStructureAndInvalidInvokeMetadata() {
    assertThrows(ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(null));
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.decodeBinary(new byte[] {(byte) 0xff}));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.COMPLETED,
                    Envelope.newBuilder().setCompleted(Completed.getDefaultInstance()))));

    CapabilityResult noError =
        CapabilityResult.newBuilder()
            .setCallId(ControlProtocolFixtures.CALL_ID)
            .setDetailsJson("{}")
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.COMPLETED,
                    Envelope.newBuilder()
                        .setCompleted(Completed.newBuilder().setResult(noError)))));

    CapabilityResult noBody =
        CapabilityResult.newBuilder()
            .setCallId(ControlProtocolFixtures.CALL_ID)
            .setError(false)
            .setDetailsJson("{}")
            .addContents(Content.getDefaultInstance())
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.COMPLETED,
                    Envelope.newBuilder().setCompleted(Completed.newBuilder().setResult(noBody)))));

    CapabilityResult missingJson =
        CapabilityResult.newBuilder()
            .setCallId(ControlProtocolFixtures.CALL_ID)
            .setError(false)
            .setDetailsJson("{}")
            .addContents(Content.newBuilder().setJson(JsonContent.getDefaultInstance()))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.COMPLETED,
                    Envelope.newBuilder()
                        .setCompleted(Completed.newBuilder().setResult(missingJson)))));

    Invoke missingArguments =
        Invoke.newBuilder()
            .setCapabilityId(ControlProtocolFixtures.CAPABILITY_ID)
            .setTimeoutMillis(0)
            .setImageInputTier(ImageInputTier.P720)
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.INVOKE, Envelope.newBuilder().setInvoke(missingArguments))));

    Invoke missingImageTier =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .clearImageInputTier()
            .build();
    Invoke unspecifiedImageTier =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setImageInputTier(ImageInputTier.IMAGE_INPUT_TIER_UNSPECIFIED)
            .build();
    Invoke unknownImageTier =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setImageInputTierValue(99)
            .build();
    for (Invoke invalidTier : List.of(missingImageTier, unspecifiedImageTier, unknownImageTier)) {
      assertThrows(
          ControlProtocolException.class,
          () ->
              ControlProtocolCodec.encodeBinary(
                  ControlProtocolFixtures.envelope(
                      MessageType.INVOKE, Envelope.newBuilder().setInvoke(invalidTier))));
    }

    Invoke invalidOutputLimit =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setMaxOutputBytes(0)
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.INVOKE, Envelope.newBuilder().setInvoke(invalidOutputLimit))));

    Invoke invalidCapability =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setCapabilityId("FS.EDIT")
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.INVOKE, Envelope.newBuilder().setInvoke(invalidCapability))));

    Invoke expectedFileOnOtherCapability =
        Invoke.newBuilder()
            .setCapabilityId("fs.read")
            .setArgumentsJson("{}")
            .setTimeoutMillis(0)
            .setExpectedFile(
                ExpectedFile.newBuilder()
                    .setPath(ControlProtocolFixtures.EXPECTED_PATH)
                    .setSha256(ControlProtocolFixtures.SHA_A))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.INVOKE,
                    Envelope.newBuilder().setInvoke(expectedFileOnOtherCapability))));

    Invoke missingExpectedSha =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setExpectedFile(
                ExpectedFile.newBuilder().setPath(ControlProtocolFixtures.EXPECTED_PATH))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.INVOKE, Envelope.newBuilder().setInvoke(missingExpectedSha))));

    Invoke newFileExpected =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setCapabilityId("fs.write")
            .setExpectedFile(
                ExpectedFile.newBuilder().setPath(ControlProtocolFixtures.EXPECTED_PATH))
            .build();
    Envelope newFileEnvelope =
        ControlProtocolFixtures.envelope(
            MessageType.INVOKE, Envelope.newBuilder().setInvoke(newFileExpected));
    Envelope decodedNewFile =
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(newFileEnvelope));
    assertEquals(false, decodedNewFile.getInvoke().getExpectedFile().hasSha256());

    Invoke invalidExpectedSha =
        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
            .setExpectedFile(
                ExpectedFile.newBuilder()
                    .setPath(ControlProtocolFixtures.EXPECTED_PATH)
                    .setSha256("A".repeat(64)))
            .build();
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.envelope(
                    MessageType.INVOKE, Envelope.newBuilder().setInvoke(invalidExpectedSha))));
  }

  /** 文本 blank、字符/UTF-8 上限、非法 Unicode 和非法资源元数据都必须拒绝。 */
  @Test
  void rejectsInvalidTextAndResourceMetadata() {
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.invokeEnvelope().toBuilder()
                    .setInvocationId("   ")
                    .build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson("{}")
                                    .addContents(
                                        ControlProtocolFixtures.resource(
                                            9105L,
                                            "text/plain",
                                            "a\u0000b",
                                            0,
                                            "b".repeat(64),
                                            null))))
                    .build()));

    for (String invalidName : new String[] {"", "\uD800"}) {
      assertThrows(
          ControlProtocolException.class,
          () ->
              ControlProtocolCodec.encodeBinary(
                  ControlProtocolFixtures.completedEnvelope().toBuilder()
                      .setCompleted(
                          Completed.newBuilder()
                              .setResult(
                                  CapabilityResult.newBuilder()
                                      .setCallId(ControlProtocolFixtures.CALL_ID)
                                      .setError(false)
                                      .setDetailsJson("{}")
                                      .addContents(
                                          ControlProtocolFixtures.resource(
                                              9105L,
                                              "text/plain",
                                              invalidName,
                                              0,
                                              "b".repeat(64),
                                              null))))
                      .build()));
    }

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson("{}")
                                    .addContents(
                                        ControlProtocolFixtures.resource(
                                            9105L, "TEXT/PLAIN", null, 0, "b".repeat(64), null))))
                    .build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson("{}")
                                    .addContents(
                                        Content.newBuilder()
                                            .setResource(
                                                ResourceContent.newBuilder()
                                                    .setMediaType("text/plain")
                                                    .setSize(0)
                                                    .setSha256("b".repeat(64))))))
                    .build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson("{}")
                                    .addContents(
                                        ControlProtocolFixtures.resource(
                                            -1L, "text/plain", null, 0, "b".repeat(64), null))))
                    .build()));
  }

  @Test
  void rejectsOversizedSerializedEnvelope() {
    String tooLarge = "x".repeat(ControlFraming.MAX_MESSAGE_BYTES);
    Envelope envelope =
        ControlProtocolFixtures.completedEnvelope().toBuilder()
            .setCompleted(
                Completed.newBuilder()
                    .setResult(
                        CapabilityResult.newBuilder()
                            .setCallId(ControlProtocolFixtures.CALL_ID)
                            .setError(false)
                            .setDetailsJson("{}")
                            .addContents(ControlProtocolFixtures.text(tooLarge))))
            .build();
    assertThrows(ControlProtocolException.class, () -> ControlProtocolCodec.encodeBinary(envelope));
  }

  /** opaque JSON 的 blank、非法 UTF-8、超限和非法 value 都只在边界拒绝，不做重序列化。 */
  @Test
  void rejectsOpaqueJsonBoundaries() {
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.invokeEnvelope().toBuilder()
                    .setInvoke(
                        ControlProtocolFixtures.invokeEnvelope().getInvoke().toBuilder()
                            .setArgumentsJson("{\"a\":\"\uD800\"}"))
                    .build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson("   ")))
                    .build()));

    String oversizedDetails =
        "{\"a\":\"" + "x".repeat(EnvironmentCapabilityResult.MAX_DETAILS_JSON_UTF8_BYTES) + "\"}";
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson(oversizedDetails)))
                    .build()));

    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                ControlProtocolFixtures.completedEnvelope().toBuilder()
                    .setCompleted(
                        Completed.newBuilder()
                            .setResult(
                                CapabilityResult.newBuilder()
                                    .setCallId(ControlProtocolFixtures.CALL_ID)
                                    .setError(false)
                                    .setDetailsJson("{}")
                                    .addContents(ControlProtocolFixtures.json("{"))))
                    .build()));
  }

  @Test
  void requiresPositiveWireExpiry() {
    var frame = uploadTicket(Map.of()).toBuilder();
    assertEquals(
        frame.build(),
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(frame.build())));
    var put = frame.getResourceUploadTicketBuilder().getPresignedPutBuilder();
    put.clearExpiresAtEpochMs();
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.decodeBinary(frame.build().toByteArray()));
    put.setExpiresAtEpochMs(0);
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.decodeBinary(frame.build().toByteArray()));
  }

  /** 预签名 PUT 头部的上限按 UTF-8 字节计：Java 不放行 Daemon(Go) 会拒绝的非 ASCII 头部。 */
  @Test
  void boundsPresignedPutHeadersByUtf8Bytes() {
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeFrame(uploadTicket(Map.of("x-amz-meta", "a".repeat(1024)))));
    assertDoesNotThrow(
        () ->
            ControlProtocolCodec.encodeFrame(uploadTicket(Map.of("x-amz-meta", "签".repeat(341)))));
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeFrame(uploadTicket(Map.of("x-amz-meta", "签".repeat(342)))));
    assertThrows(
        ControlProtocolException.class,
        () -> ControlProtocolCodec.encodeFrame(uploadTicket(Map.of("签".repeat(342), "v"))));
  }

  @Test
  void validatesP2pOfferDirectionsAndAnswerFailureControlMessages() {
    String signalId = "11111111-1111-4111-8111-111111111111";
    Long environmentId = 9104L;
    String instanceId = "33333333-3333-4333-8333-333333333333";
    Envelope forwardedOffer =
        Envelope.newBuilder()
            .setMessageType(MessageType.P2P_SIGNAL)
            .setEnvironmentId(environmentId)
            .setP2PSignal(
                P2pSignal.newBuilder()
                    .setSignalId(signalId)
                    .setOffer("offer")
                    .setPeerKey(ByteString.copyFrom(new byte[32]))
                    .setNetwork(P2pNetwork.newBuilder().setDaemonUdpPort(65535)))
            .build();
    assertEquals(
        forwardedOffer,
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(forwardedOffer)));

    Envelope daemonOffer =
        forwardedOffer.toBuilder()
            .setP2PSignal(
                P2pSignal.newBuilder()
                    .setSignalId(signalId)
                    .setOffer("offer")
                    .setEnvironmentId(environmentId)
                    .setDaemonInstanceId(instanceId))
            .build();
    assertEquals(
        daemonOffer,
        ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(daemonOffer)));

    for (P2pSignal reply :
        List.of(
            P2pSignal.newBuilder().setSignalId(signalId).setAnswer("answer").build(),
            P2pSignal.newBuilder().setSignalId(signalId).setFailure("UNAUTHORIZED").build())) {
      Envelope envelope = forwardedOffer.toBuilder().setP2PSignal(reply).build();
      assertEquals(
          envelope, ControlProtocolCodec.decodeBinary(ControlProtocolCodec.encodeBinary(envelope)));
    }
    assertThrows(
        ControlProtocolException.class,
        () ->
            ControlProtocolCodec.encodeBinary(
                forwardedOffer.toBuilder()
                    .setP2PSignal(forwardedOffer.getP2PSignal().toBuilder().clearNetwork())
                    .build()));
  }

  private static Envelope uploadTicket(Map<String, String> headers) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.RESOURCE_UPLOAD_TICKET)
        .setEnvironmentId(9102L)
        .setInvocationId("22222222-2222-4222-8222-222222222222")
        .setResourceUploadTicket(
            ResourceUploadTicket.newBuilder()
                .setTransferId("33333333-3333-4333-8333-333333333333")
                .setUploadId(9103L)
                .setState(TicketState.TICKET_PENDING)
                .setPresignedPut(
                    PresignedPut.newBuilder()
                        .setMethod("PUT")
                        .setUrl("https://bucket.example.com/key?signature=abc")
                        .putAllHeaders(headers)
                        .setExpiresAtEpochMs(1L))
                .build())
        .build();
  }
}
