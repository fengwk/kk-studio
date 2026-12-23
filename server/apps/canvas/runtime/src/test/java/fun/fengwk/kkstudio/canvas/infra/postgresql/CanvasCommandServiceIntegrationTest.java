package fun.fengwk.kkstudio.canvas.infra.postgresql;

import static fun.fengwk.kkstudio.canvas.CanvasTestAssertions.assertValidation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import fun.fengwk.kkstudio.canvas.CanvasCommand;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult.Accepted;
import fun.fengwk.kkstudio.canvas.CanvasCommandResult.Conflicted;
import fun.fengwk.kkstudio.canvas.CanvasConflict;
import fun.fengwk.kkstudio.canvas.CanvasDocument;
import fun.fengwk.kkstudio.canvas.CanvasFunction;
import fun.fengwk.kkstudio.canvas.CanvasGroupPatch;
import fun.fengwk.kkstudio.canvas.CanvasNodePatch;
import fun.fengwk.kkstudio.canvas.CanvasPatch;
import fun.fengwk.kkstudio.canvas.CanvasResource;
import fun.fengwk.kkstudio.canvas.CanvasResourceInput;
import fun.fengwk.kkstudio.canvas.CanvasResourceNode;
import fun.fengwk.kkstudio.canvas.CanvasSnapshot;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.CanvasUploadOwnership;
import fun.fengwk.kkstudio.canvas.function.CanvasJson;
import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;

import java.util.List;
import java.util.UUID;

/**
 * typed command 的 PostgreSQL 接受语义：原子性、幂等、语义组前置条件与资源生命周期。
 *
 * <p>断言都落在真实数据库行上，因此“拒绝不留部分写入”“接受恰好前进一次 revision”“重复请求只返回当时的接受位置”等事实不由 mock 声称，而由提交后的行状态证明。
 */
class CanvasCommandServiceIntegrationTest extends PostgresCanvasInfraTestSupport {

  private static final CanvasTransform TRANSFORM = new CanvasTransform(0, 0, 10, 10);
  private static final UUID USER_ID = UUID.randomUUID();
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(USER_ID, "user", StudioRole.USER);

  @Autowired private CanvasCommandService commandService;
  @Autowired private CanvasDocuments canvasDocuments;
  @Autowired private CanvasQueryService queryService;
  @MockitoBean private CanvasUploadOwnership uploadOwnership;

  @BeforeEach
  void configureReadyUploadFixture() {
    when(uploadOwnership.lockReady(any(UUID.class), eq(USER_ID)))
        .thenAnswer(
            invocation ->
                new CanvasUploadOwnership.ReadyUpload(invocation.getArgument(0), "image.png"));
  }

  /** 画布创建只接受可显示标题，revision 从 0 开始。 */
  @Test
  void createCanvasValidatesAndNormalizesTitle() {
    CanvasDocument document = canvasDocuments.create(UUID.randomUUID(), "  canvas  ");
    assertEquals("canvas", document.title());
    assertEquals(0L, document.revision());
    assertEquals(document, canvasStore.findDocument(document.id()).orElseThrow());

    assertValidation(() -> canvasDocuments.create(UUID.randomUUID(), null));
    assertValidation(() -> canvasDocuments.create(UUID.randomUUID(), "   "));
    assertValidation(() -> canvasDocuments.create(UUID.randomUUID(), "bad\nname"));
    assertValidation(() -> canvasDocuments.create(UUID.randomUUID(), "x".repeat(257)));
  }

  /** 多命令批要么整体提交、要么整体不提交：接受后所有行与 revision 同时可见，patch 携带完整变化集。 */
  @Test
  void acceptedBatchCommitsEveryRowAndAdvancesRevisionOnce() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    UUID nodeId = UUID.randomUUID();
    UUID groupId = UUID.randomUUID();

    CanvasCommandResult result =
        apply(
            canvasId,
            List.of(
                new CanvasCommand.CreateGroup(groupId, "group", TRANSFORM),
                new CanvasCommand.CreateNode(
                    nodeId,
                    "node",
                    TRANSFORM,
                    List.of(new CanvasResourceInput.Text("text", "body"))),
                new CanvasCommand.SetNodeGroup(nodeId, null, groupId)));

    Accepted accepted = assertInstanceOf(Accepted.class, result);
    assertEquals(1L, accepted.patch().revision());
    CanvasResourceNode patchedNode =
        assertInstanceOf(CanvasNodePatch.Upsert.class, accepted.patch().nodes().get(0)).node();
    assertEquals(nodeId, patchedNode.id());
    assertEquals(groupId, patchedNode.groupId());
    assertEquals("body", patchedNode.resources().get(0).textContent());
    assertInstanceOf(CanvasGroupPatch.Upsert.class, accepted.patch().groups().get(0));

    CanvasSnapshot snapshot = findSnapshot(canvasId);
    assertEquals(1L, snapshot.document().revision());
    assertEquals(List.of(nodeId), snapshot.nodes().stream().map(CanvasResourceNode::id).toList());
    assertEquals(groupId, snapshot.nodes().get(0).groupId());
    assertEquals(1, snapshot.nodes().get(0).resources().size());
    assertEquals(1L, recordedAcceptedRevision(canvasId));
  }

  /** 不同节点、同节点不同语义组互不覆盖：两个基于同一编辑基线的批都成功；同语义组的过期批返回服务端权威值且不写入任何行。 */
  @Test
  void perGroupBaselinesRejectOnlyTheStaleGroup() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture first = addTextNode(canvasId, "first");
    NodeFixture second = addTextNode(canvasId, "second");

    assertInstanceOf(
        Accepted.class,
        apply(
            canvasId,
            List.of(
                new CanvasCommand.RenameNode(second.nodeId, second.name, "renamed"),
                new CanvasCommand.UpdateNodeTransform(
                    first.nodeId, new CanvasTransform(5, 6, 20, 20), first.transform))));
    assertInstanceOf(
        Accepted.class,
        apply(
            canvasId,
            List.of(new CanvasCommand.RenameNode(first.nodeId, first.name, "renamed-first"))));

    Conflicted stale =
        assertInstanceOf(
            Conflicted.class,
            apply(
                canvasId,
                List.of(new CanvasCommand.RenameNode(second.nodeId, second.name, "again"))));

    CanvasConflict.StaleNode conflict =
        assertInstanceOf(CanvasConflict.StaleNode.class, stale.conflicts().get(0));
    assertEquals(CanvasConflict.NodeGroup.NAME, conflict.group());
    assertEquals("renamed", conflict.current().name());
    assertEquals(2L, findSnapshot(canvasId).document().revision());
    assertEquals(
        "renamed",
        findSnapshot(canvasId).nodes().stream()
            .filter(node -> node.id().equals(second.nodeId))
            .findFirst()
            .orElseThrow()
            .name());
  }

  /** 无变化的批不推进 revision，但仍记录接受位置；相同请求重放只返回当时的接受位置。 */
  @Test
  void noOpBatchAndExactReplayReturnRecordedRevision() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture node = addTextNode(canvasId, "body");
    List<CanvasCommand> commands =
        List.of(
            new CanvasCommand.RenameNode(node.nodeId, node.name, node.name),
            new CanvasCommand.SetNodeResources(
                node.nodeId,
                List.of(node.resourceId),
                List.of(new CanvasResourceInput.Keep(node.resourceId))));

    Accepted accepted = assertInstanceOf(Accepted.class, apply(canvasId, commands));
    assertEquals(0L, accepted.patch().revision());
    assertTrue(accepted.patch().isEmpty());
    assertEquals(0L, recordedAcceptedRevision(canvasId));

    UUID idempotencyKey = UUID.randomUUID();
    Accepted first =
        assertInstanceOf(
            Accepted.class,
            commandService.applyCommandsFromUploads(canvasId, idempotencyKey, commands, PRINCIPAL));
    Accepted replay =
        assertInstanceOf(
            Accepted.class,
            commandService.applyCommandsFromUploads(canvasId, idempotencyKey, commands, PRINCIPAL));
    assertEquals(first.patch(), replay.patch());
    assertEquals(0L, replay.patch().revision());
    assertTrue(replay.patch().isEmpty());
  }

  /** 上传已消费、画布又继续推进时，原批次仍可精确重放，只返回原回执。 */
  @Test
  void exactReplayReturnsRecordedReceiptWithoutConsumedUpload() {
    UUID canvasId = canvasDocuments.create(USER_ID, "canvas").id();
    UUID idempotencyKey = UUID.randomUUID();
    UUID uploadId = UUID.randomUUID();
    UUID blobId = addBlob();
    UUID nodeId = UUID.randomUUID();
    when(uploadOwnership.lockReady(uploadId, USER_ID))
        .thenReturn(new CanvasUploadOwnership.ReadyUpload(blobId, "image.png"))
        .thenThrow(DomainException.notFound("upload"));
    List<CanvasCommand> commands =
        List.of(
            new CanvasCommand.CreateNode(
                nodeId,
                "node",
                TRANSFORM,
                List.of(new CanvasResourceInput.Blob("client.png", uploadId))));

    Accepted first = assertInstanceOf(Accepted.class, apply(canvasId, idempotencyKey, commands));
    assertEquals(1L, first.patch().revision());
    apply(canvasId, List.of(new CanvasCommand.RenameNode(nodeId, "node", "renamed")));

    Accepted replay = assertInstanceOf(Accepted.class, apply(canvasId, idempotencyKey, commands));
    assertEquals(CanvasPatch.receipt(first.patch().revision()), replay.patch());
    assertEquals(2L, findSnapshot(canvasId).document().revision());
    verify(uploadOwnership).lockReady(uploadId, USER_ID);
    verify(uploadOwnership).delete(uploadId, USER_ID);
  }

  /** 相同幂等键绑定不同请求指纹时必须拒绝，且不写入任何行。 */
  @Test
  void idempotencyKeyBoundToAnotherRequestIsRejected() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture node = addTextNode(canvasId, "body");
    UUID idempotencyKey = UUID.randomUUID();
    apply(
        canvasId,
        idempotencyKey,
        List.of(new CanvasCommand.RenameNode(node.nodeId, node.name, "a")));

    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                apply(
                    canvasId,
                    idempotencyKey,
                    List.of(new CanvasCommand.RenameNode(node.nodeId, node.name, "b"))));

    assertEquals(DomainErrorCode.CONFLICT, conflict.code());
    assertEquals("IDEMPOTENCY_CONFLICT", conflict.reason());
    assertEquals("a", findSnapshot(canvasId).nodes().get(0).name());
    assertEquals(1L, findSnapshot(canvasId).document().revision());
  }

  /** 缺失画布的写入准入直接失败，不隐式创建聚合。 */
  @Test
  void missingCanvasIsRejected() {
    UUID canvasId = UUID.randomUUID();
    DomainException conflict =
        assertThrows(
            DomainException.class,
            () ->
                apply(
                    canvasId,
                    List.of(
                        new CanvasCommand.CreateNode(
                            UUID.randomUUID(),
                            "node",
                            TRANSFORM,
                            List.of(new CanvasResourceInput.Text("text", "body"))))));

    assertEquals(DomainErrorCode.NOT_FOUND, conflict.code());
    assertEquals("canvas", conflict.resource());
    assertTrue(canvasStore.findDocument(canvasId).isEmpty());
  }

  /** 文本编辑创建新的不可变内容行：旧行删除、新行占据原槽位，之前的资源 id 不再可见。 */
  @Test
  void textEditReplacesResourceRow() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture node = addTextNode(canvasId, "before");

    Accepted accepted =
        assertInstanceOf(
            Accepted.class,
            apply(
                canvasId,
                List.of(
                    new CanvasCommand.SetNodeResources(
                        node.nodeId,
                        List.of(node.resourceId),
                        List.of(new CanvasResourceInput.Text("text", "after"))))));

    CanvasResourceNode patched =
        assertInstanceOf(CanvasNodePatch.Upsert.class, accepted.patch().nodes().get(0)).node();
    CanvasResource current = patched.resources().get(0);
    assertEquals("after", current.textContent());
    assertEquals(0, current.resourceIndex());
    assertNotEquals(node.resourceId, current.id());
    assertTrue(resourceRepository.findById(canvasId, node.resourceId).isEmpty());
    assertTrue(resourceRepository.findById(canvasId, current.id()).isPresent());
  }

  /** 媒体资源被替换时行与 Blob 引用一起回收：行删除与 ref_count 递减同事务。 */
  @Test
  void replacingBlobResourceReleasesBlobReference() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    UUID blobId = addBlob();
    UUID nodeId = UUID.randomUUID();
    Accepted created =
        assertInstanceOf(
            Accepted.class,
            apply(
                canvasId,
                List.of(
                    new CanvasCommand.CreateNode(
                        nodeId,
                        "media",
                        TRANSFORM,
                        List.of(new CanvasResourceInput.Blob("image.png", blobId))))));
    UUID resourceId =
        assertInstanceOf(CanvasNodePatch.Upsert.class, created.patch().nodes().get(0))
            .node()
            .resources()
            .get(0)
            .id();
    assertEquals(1, blobRefCount(blobId));

    assertInstanceOf(
        Accepted.class,
        apply(
            canvasId,
            List.of(
                new CanvasCommand.SetNodeResources(
                    nodeId,
                    List.of(resourceId),
                    List.of(new CanvasResourceInput.Blob("image.png", addBlob()))))));

    assertTrue(resourceRepository.findById(canvasId, resourceId).isEmpty());
    // 最后一个引用归零，生命周期状态由引用计数派生。
    assertEquals(0, blobRefCount(blobId));
  }

  /** 仍被 Run pin 的历史资源只解除挂接：行与内容保留，供冻结输入继续读取。 */
  @Test
  void pinnedResourceIsDetachedInsteadOfDeleted() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture node = addTextNode(canvasId, "pinned");
    canvasStore.updateNode(node.record(function()));
    UUID requestId = addPinnedRun(canvasId, node.nodeId, node.resourceId);

    assertInstanceOf(
        Accepted.class,
        apply(
            canvasId,
            List.of(
                new CanvasCommand.SetNodeResources(
                    node.nodeId,
                    List.of(node.resourceId),
                    List.of(new CanvasResourceInput.Text("text", "replacement"))))));

    CanvasResource detached = resourceRepository.findById(canvasId, node.resourceId).orElseThrow();
    assertNull(detached.ownerNodeId());
    assertEquals("pinned", detached.textContent());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(1) from canvas_function_resource_pin where node_id = ? and request_id = ?",
            Integer.class,
            node.nodeId,
            requestId));
  }

  @Test
  void clearingFunctionRemovesSettledRunPinsAndWork() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture source = addTextNode(canvasId, "input");
    NodeFixture node = addTextNode(canvasId, "output");
    CanvasFunction function = function();
    canvasStore.updateNode(node.record(function));
    addPinnedRun(canvasId, node.nodeId, source.resourceId);
    jdbc.update(
        "insert into durable_work (target_kind, target_id, available_at, wake_version)"
            + " values ('CANVAS_RUN', ?, current_timestamp, 1)",
        node.nodeId);

    // 旧规划把终态 Run 留在无 Function 的节点 patch 中，投影校验因此拒绝整批。
    Accepted accepted =
        assertInstanceOf(
            Accepted.class,
            apply(
                canvasId,
                List.of(
                    new CanvasCommand.SetNodeFunction(node.nodeId, function, null),
                    new CanvasCommand.SetNodeResources(
                        source.nodeId,
                        List.of(source.resourceId),
                        List.of(new CanvasResourceInput.Text("text", "replacement"))))));

    CanvasResourceNode patchedNode =
        accepted.patch().nodes().stream()
            .map(patch -> assertInstanceOf(CanvasNodePatch.Upsert.class, patch).node())
            .filter(patched -> patched.id().equals(node.nodeId))
            .findFirst()
            .orElseThrow();
    assertNull(patchedNode.function());
    assertNull(patchedNode.run());
    assertEquals(
        List.of(node.resourceId),
        patchedNode.resources().stream().map(CanvasResource::id).toList());
    CanvasSnapshot snapshot = findSnapshot(canvasId);
    assertEquals(1L, accepted.patch().revision());
    assertEquals(accepted.patch().revision(), snapshot.document().revision());
    assertTrue(snapshot.nodes().contains(patchedNode));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from canvas_function_run where node_id = ?",
            Integer.class,
            node.nodeId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from canvas_function_resource_pin where node_id = ?",
            Integer.class,
            node.nodeId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'CANVAS_RUN' and target_id = ?",
            Integer.class,
            node.nodeId));
    // 同批换槽后已无 owner 的输入资源也要随最后一个 pin 回收。
    assertTrue(resourceRepository.findById(canvasId, source.resourceId).isEmpty());
  }

  /** 删除被引用节点必须先显式解除引用；同一原子批内解除后可删除，并清理 Run 行与 pin。 */
  @Test
  void referencedNodeDeletionRequiresExplicitRelease() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture source = addTextNode(canvasId, "images");
    canvasStore.updateNode(source.record(function()));
    addPinnedRun(canvasId, source.nodeId, source.resourceId);
    NodeFixture consumer = addFunctionNode(canvasId, "video.generate");
    CanvasFunction referencing =
        new CanvasFunction(
            "video.generate",
            CanvasJson.parseObject(
                "{\"prompt\":{\"segments\":[{\"type\":\"resource\",\"nodeId\":\""
                    + source.nodeId
                    + "\",\"index\":0}]}}"));
    assertInstanceOf(
        Accepted.class,
        apply(
            canvasId,
            List.of(new CanvasCommand.SetNodeFunction(consumer.nodeId, function(), referencing))));

    Conflicted rejected =
        assertInstanceOf(
            Conflicted.class,
            apply(
                canvasId,
                List.of(
                    new CanvasCommand.DeleteNode(
                        source.nodeId, List.of(source.resourceId), function()))));
    CanvasConflict.NodeReferenced conflict =
        assertInstanceOf(CanvasConflict.NodeReferenced.class, rejected.conflicts().get(0));
    assertEquals(List.of(consumer.nodeId), conflict.referencingNodeIds());
    assertNotNull(canvasStore.findNode(canvasId, source.nodeId).orElse(null));

    assertInstanceOf(
        Accepted.class,
        apply(
            canvasId,
            List.of(
                new CanvasCommand.SetNodeFunction(
                    consumer.nodeId,
                    referencing,
                    new CanvasFunction("video.generate", CanvasJson.parseObject("{}"))),
                new CanvasCommand.DeleteNode(
                    source.nodeId, List.of(source.resourceId), function()))));

    assertTrue(canvasStore.findNode(canvasId, source.nodeId).isEmpty());
    assertTrue(resourceRepository.findById(canvasId, source.resourceId).isEmpty());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(1) from canvas_function_run where node_id = ?",
            Integer.class,
            source.nodeId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(1) from canvas_function_resource_pin where node_id = ?",
            Integer.class,
            source.nodeId));
  }

  /** 分组命令保持成员一致，删除分组要求成员基线与当前一致。 */
  @Test
  void groupDeletionRequiresMemberBaseline() {
    UUID canvasId = canvasDocuments.create(UUID.randomUUID(), "canvas").id();
    NodeFixture node = addTextNode(canvasId, "body");
    UUID groupId = UUID.randomUUID();
    apply(
        canvasId,
        List.of(
            new CanvasCommand.CreateGroup(groupId, "group", TRANSFORM),
            new CanvasCommand.SetNodeGroup(node.nodeId, null, groupId)));

    Conflicted stale =
        assertInstanceOf(
            Conflicted.class,
            apply(canvasId, List.of(new CanvasCommand.DeleteGroup(groupId, List.of()))));
    assertInstanceOf(CanvasConflict.StaleNode.class, stale.conflicts().get(0));
    assertTrue(findSnapshot(canvasId).groups().stream().anyMatch(g -> g.id().equals(groupId)));

    assertInstanceOf(
        Accepted.class,
        apply(canvasId, List.of(new CanvasCommand.DeleteGroup(groupId, List.of(node.nodeId)))));
    assertTrue(findSnapshot(canvasId).groups().stream().noneMatch(g -> g.id().equals(groupId)));
    assertNull(canvasStore.findNode(canvasId, node.nodeId).orElseThrow().groupId());
  }

  /** Run 行只能挂在 Function 节点上，pin 夹具因此需要节点带函数配置。 */
  private static CanvasFunction function() {
    return new CanvasFunction("video.generate", CanvasJson.parseObject("{}"));
  }

  private CanvasCommandResult apply(UUID canvasId, List<CanvasCommand> commands) {
    return commandService.applyCommandsFromUploads(
        canvasId, UUID.randomUUID(), commands, PRINCIPAL);
  }

  private CanvasCommandResult apply(
      UUID canvasId, UUID idempotencyKey, List<CanvasCommand> commands) {
    return commandService.applyCommandsFromUploads(canvasId, idempotencyKey, commands, PRINCIPAL);
  }

  private CanvasSnapshot findSnapshot(UUID canvasId) {
    return queryService.findSnapshot(canvasId).orElseThrow();
  }

  /** 当前接受位置由去重表记录，因为 document 的 revision 只反映写入次数。 */
  private long recordedAcceptedRevision(UUID canvasId) {
    return jdbc.queryForObject(
        "select coalesce(max(accepted_version), -1) from canvas_command_dedup where canvas_id = ?",
        Long.class,
        canvasId);
  }

  /** 直接写入一条已终止 Run 与一条 INPUT pin，用于验证 pin 保护与清理路径。 */
  private UUID addPinnedRun(UUID canvasId, UUID nodeId, UUID resourceId) {
    UUID requestId = UUID.randomUUID();
    jdbc.update(
        "insert into canvas_function_run"
            + " (space_id, node_id, request_id, actor_user_id, status, attempt, state, updated_at, created_at)"
            + " values ('00000000-0000-0000-0000-000000000001'::uuid, ?, ?, ?, 'CANCELLED', 0, cast(? as jsonb), current_timestamp, current_timestamp)",
        nodeId,
        requestId,
        ACTOR_USER_ID,
        minimalRunState("CANCELLED"));
    jdbc.update(
        "insert into canvas_function_resource_pin"
            + " (canvas_id, node_id, request_id, role, resource_id) values (?, ?, ?, 'INPUT', ?)",
        canvasId,
        nodeId,
        requestId,
        resourceId);
    return requestId;
  }

  private UUID addBlob() {
    UUID blobId = UUID.randomUUID();
    jdbc.update(
        "insert into storage_blob (id, sha256, size_bytes, media_type, width, height, ref_count)"
            + " values (?, ?, ?, ?, ?, ?, 1)",
        blobId,
        String.format("%064x", blobId.getLeastSignificantBits() & Long.MAX_VALUE),
        3L,
        "image/png",
        1,
        1);
    return blobId;
  }

  private int blobRefCount(UUID blobId) {
    return jdbc.queryForObject(
        "select ref_count from storage_blob where id = ?", Integer.class, blobId);
  }
}
