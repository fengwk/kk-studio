package fun.fengwk.kkstudio.platform.harness.response;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.key;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.id;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.idText;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.snapshot;
import static fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapperTestSupport.withVersion;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.CancelledThreadInput;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessManualCompactionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessStoppedThreadReceiptDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactResultDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadSnapshotDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadStopResultDTO;
import fun.fengwk.kkstudio.platformtest.harness.HarnessRuntimeTestFixtures;

import java.util.List;
import java.util.Map;

class HarnessRuntimeResponseMapperResultTest {

  @Test
  void passesStoppedManualCompactionReasonThroughAsStableName() {
    // DTO 只透传稳定枚举名；前端负责本地化，API 不新增私有 reason 枚举。
    HarnessManualCompactionDTO dto =
        HarnessRuntimeResponseMapper.toManualCompactionDto(
            ManualCompactionAvailability.disabled(
                ManualCompactionAvailability.DisabledReason.THREAD_STOPPED));

    assertFalse(dto.getAvailable());
    assertEquals("THREAD_STOPPED", dto.getDisabledReason());
  }

  @Test
  void projectsCompactResultNullableChildThreadAndRejectsThreadMismatch() {
    // Native acceptance has no child; the control ID and the start Entry are distinct.
    CompactThreadResult nativeResult =
        new CompactThreadResult(HarnessRuntimeTestFixtures.thread(id(1)), id(3), id(2), null);
    HarnessThreadCompactResultDTO nativeDto =
        HarnessRuntimeResponseMapper.toCompactResultDto(
            nativeResult,
            HarnessRuntimeTestFixtures.idleSnapshot(),
            HarnessResponseCatalog.Lookup.empty());
    assertEquals(idText(3), nativeDto.getControlId());
    assertEquals(idText(2), nativeDto.getCompactionStartEntryId());
    assertNull(nativeDto.getChildThreadId());

    CompactThreadResult accepted =
        new CompactThreadResult(HarnessRuntimeTestFixtures.thread(id(1)), id(3), id(2), id(10));
    assertEquals(
        idText(10),
        HarnessRuntimeResponseMapper.toCompactResultDto(
                accepted,
                HarnessRuntimeTestFixtures.idleSnapshot(),
                HarnessResponseCatalog.Lookup.empty())
            .getChildThreadId());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HarnessRuntimeResponseMapper.toCompactResultDto(
                accepted,
                HarnessRuntimeTestFixtures.idleSnapshot(id(99)),
                HarnessResponseCatalog.Lookup.empty()));
  }

  @Test
  void projectsStoppedAndReplayedStopResultsWithReceipts() {
    // STOPPED/REPLAYED 两态与每节点聚合回执由 StopResult 唯一决定。
    StoppedThreadReceipt receipt =
        new StoppedThreadReceipt(
            id(1),
            key(5),
            id(6),
            3,
            List.of(
                new CancelledThreadInput(
                    1, key(50), new UserMessageCommandPayload(AgentMessage.user("first"))),
                new CancelledThreadInput(
                    2,
                    key(51),
                    new UserMessageCommandPayload(
                        new AgentMessage(
                            AgentMessageRole.USER,
                            List.of(
                                ResourceMessageContent.media(
                                    key(70), "report.txt", "preview", null)))))),
            JobCancelReason.USER,
            null,
            null);
    StopResult stopped =
        new StopResult(false, HarnessRuntimeTestFixtures.thread(id(1)), List.of(receipt));
    HarnessThreadStopResultDTO stoppedDto =
        HarnessRuntimeResponseMapper.toStopResultDto(
            stopped,
            HarnessRuntimeTestFixtures.idleSnapshot(),
            HarnessResponseCatalog.Lookup.empty());

    assertEquals(HarnessThreadStopResultDTO.Status.STOPPED, stoppedDto.getStatus());
    assertEquals(1, stoppedDto.getStoppedThreads().size());
    HarnessStoppedThreadReceiptDTO receiptDto = stoppedDto.getStoppedThreads().getFirst();
    assertEquals(idText(1), receiptDto.getThreadId());
    assertEquals(key(5).toString(), receiptDto.getStopRequestId());
    assertEquals(idText(6), receiptDto.getStopBoundaryEntryId());
    assertEquals(3, receiptDto.getCancelledCommandCount());
    assertEquals(2, receiptDto.getCancelledInputs().size());
    assertEquals(
        ThreadCommandType.USER_MESSAGE, receiptDto.getCancelledInputs().getFirst().getType());
    assertTrue(
        JsonValues.write(receiptDto.getCancelledInputs().getFirst().getPayload())
            .contains("first"));
    assertTrue(
        JsonValues.write(receiptDto.getCancelledInputs().get(1).getPayload())
            .contains(key(70).toString()));

    StopResult replay = new StopResult(true, stopped.thread(), stopped.stoppedThreads());
    HarnessThreadStopResultDTO replayDto =
        HarnessRuntimeResponseMapper.toStopResultDto(
            replay,
            HarnessRuntimeTestFixtures.idleSnapshot(),
            HarnessResponseCatalog.Lookup.empty());
    assertEquals(HarnessThreadStopResultDTO.Status.REPLAYED, replayDto.getStatus());
    assertEquals(1, replayDto.getStoppedThreads().size());
  }

  /** 测试意图：snapshot 必须把该 Thread 自己的持久 Stop 回执一并投影，供刷新或未打开子页恢复草稿。 */
  @Test
  void projectsStopReceiptsFromSnapshot() {
    var settings = HarnessRuntimeTestFixtures.settings();
    var identity =
        new TurnIdentity(
            id(73),
            id(70),
            id(999),
            new TurnIdentity.AgentRef(settings.agentId(), id(70), "builtin"),
            null,
            List.of(),
            1L);
    var payload =
        new UserMessageCommandPayload(
            AgentMessage.user("draft"), identity, settings, "{\"internal\":true}");
    var queued =
        new ThreadCommand(
            id(1),
            1,
            payload,
            key(50),
            ThreadCommandPayloadJsonCodec.requestHash(payload),
            null,
            null,
            null,
            HarnessRuntimeTestFixtures.NOW);
    StoppedThreadReceipt receipt =
        new StoppedThreadReceipt(
            id(1),
            key(5),
            null,
            1,
            List.of(new CancelledThreadInput(1, key(50), payload)),
            JobCancelReason.USER,
            null,
            null);
    ThreadSnapshot snapshot =
        snapshot(
            HarnessRuntimeTestFixtures.thread(id(1)),
            new EntryPath(List.of(HarnessRuntimeTestFixtures.rootEntry())),
            List.of(),
            null,
            List.of(),
            List.of(receipt),
            List.of(),
            ThreadRuntimeStatus.IDLE,
            null,
            List.of());

    HarnessThreadSnapshotDTO dto =
        HarnessRuntimeResponseMapper.toSnapshotDto(
            snapshot, Map.of(), HarnessResponseCatalog.Lookup.empty());

    assertEquals(1, dto.getStopReceipts().size());
    HarnessStoppedThreadReceiptDTO receiptDto = dto.getStopReceipts().getFirst();
    assertEquals(idText(1), receiptDto.getThreadId());
    assertEquals(key(5).toString(), receiptDto.getStopRequestId());
    assertNull(receiptDto.getStopBoundaryEntryId());
    for (var visible :
        List.of(
            HarnessRuntimeResponseMapper.toCommandDto(queued).getPayload(),
            receiptDto.getCancelledInputs().getFirst().getPayload())) {
      assertEquals("draft", visible.at("/message/contents/0/text").asString());
      assertFalse(visible.has("identity"));
      assertFalse(visible.has("settings"));
      assertFalse(visible.has("preparation"));
    }
  }

  @Test
  void acceptsStopSnapshotAdvancedAfterCommit() {
    // 测试意图：Stop 事务提交后，被取消的执行体（退出确认事务）又推进了同一 Thread 的 version；
    // 回读快照的版本更高只是一次合法的并发推进，不能用 version 等值断言把已生效的 Stop 报成失败响应。
    StoppedThreadReceipt receipt =
        new StoppedThreadReceipt(
            id(1), key(5), null, 0, List.of(), JobCancelReason.USER, null, null);
    StopResult result =
        new StopResult(false, HarnessRuntimeTestFixtures.thread(id(1)), List.of(receipt));
    ThreadSnapshot original = HarnessRuntimeTestFixtures.idleSnapshot();
    ThreadSnapshot readBack = withVersion(original, 4);
    assertEquals(original.thread().touchVersion(original.thread().updatedAt()), readBack.thread());

    HarnessThreadStopResultDTO dto =
        HarnessRuntimeResponseMapper.toStopResultDto(
            result, readBack, HarnessResponseCatalog.Lookup.empty());

    assertEquals(HarnessThreadStopResultDTO.Status.STOPPED, dto.getStatus());
    // DTO 必须反映回读到的权威当前 Thread，而不是 Stop 事务内的历史 version。
    assertEquals(Long.valueOf(4), dto.getThread().getVersion());
    assertEquals(1, dto.getStoppedThreads().size());
  }

  @Test
  void rejectsStopSnapshotOfAnotherThreadOrOlderVersion() {
    // 测试意图：Thread 身份始终是硬断言；版本不一致只在「回读更旧」时说明快照不是 Stop 后的权威状态。
    StopResult result = new StopResult(false, HarnessRuntimeTestFixtures.thread(id(1)), List.of());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HarnessRuntimeResponseMapper.toStopResultDto(
                result,
                HarnessRuntimeTestFixtures.idleSnapshot(id(99)),
                HarnessResponseCatalog.Lookup.empty()));
    ThreadSnapshot original = HarnessRuntimeTestFixtures.idleSnapshot();
    ThreadSnapshot older = withVersion(original, 2);
    assertEquals(original.thread(), older.thread().touchVersion(original.thread().updatedAt()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            HarnessRuntimeResponseMapper.toStopResultDto(
                result, older, HarnessResponseCatalog.Lookup.empty()));
  }
}
