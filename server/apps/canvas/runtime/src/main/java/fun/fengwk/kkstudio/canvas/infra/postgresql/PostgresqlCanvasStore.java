package fun.fengwk.kkstudio.canvas.infra.postgresql;

import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.canvas.CanvasDocument;
import fun.fengwk.kkstudio.canvas.CanvasGroup;
import fun.fengwk.kkstudio.canvas.CanvasTransform;
import fun.fengwk.kkstudio.canvas.CommandDedup;
import fun.fengwk.kkstudio.canvas.NodeRecord;
import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Canvas document 可变行状态（document/node/group/dedup）的 PostgreSQL 持久化。
 *
 * <p>锁语义是跨域事务协议的一部分：命令与 Function Run 先锁 document，Function Run 再锁 node。保留 PostgreSQL 的 {@code FOR
 * UPDATE} 行为。引用连线是 args 的读取投影，不存为独立的行。
 */
@Repository
public class PostgresqlCanvasStore {

  private final CanvasDocumentJdbcStore documentStore;
  private final CanvasNodeJdbcStore nodeStore;
  private final CanvasGroupJdbcStore groupStore;
  private final CanvasCommandDedupJdbcStore commandDedupStore;
  private final PostgresqlCanvasChangeNotifier notifier;

  public PostgresqlCanvasStore(
      CanvasDocumentJdbcStore documentStore,
      CanvasNodeJdbcStore nodeStore,
      CanvasGroupJdbcStore groupStore,
      CanvasCommandDedupJdbcStore commandDedupStore,
      PostgresqlCanvasChangeNotifier notifier) {
    this.documentStore = Objects.requireNonNull(documentStore, "documentStore");
    this.nodeStore = Objects.requireNonNull(nodeStore, "nodeStore");
    this.groupStore = Objects.requireNonNull(groupStore, "groupStore");
    this.commandDedupStore = Objects.requireNonNull(commandDedupStore, "commandDedupStore");
    this.notifier = Objects.requireNonNull(notifier, "notifier");
  }

  @Transactional
  public CanvasDocument addDocument(UUID canvasId, String title) {
    CanvasDocumentDO document = new CanvasDocumentDO();
    document.setId(canvasId);
    document.setTitle(title);
    boolean inserted = documentStore.insert(document) == 1;
    CanvasDocumentDO persisted =
        documentStore.findById(canvasId).orElseThrow(() -> DomainException.notFound("canvas"));
    if (!inserted && !title.equals(persisted.getTitle())) {
      throw DomainException.conflict(
          "IDEMPOTENCY_KEY_REUSED", "Canvas identity already has another title");
    }
    if (inserted) {
      notifier.revisionChanged(canvasId, persisted.getRevision());
    }
    return toDomain(persisted);
  }

  /** 删除文档前清理命令回执；调用方须先清理画布内容。 */
  public void deleteDocument(UUID canvasId) {
    commandDedupStore.deleteByCanvasId(canvasId);
    if (documentStore.deleteById(canvasId) != 1) {
      throw new IllegalStateException("delete canvas document failed: " + canvasId);
    }
  }

  public Optional<CanvasDocument> findDocument(UUID canvasId) {
    return documentStore.findById(canvasId).map(PostgresqlCanvasStore::toDomain);
  }

  public Optional<CanvasDocument> lockDocument(UUID canvasId) {
    return documentStore.findByIdForUpdate(canvasId).map(PostgresqlCanvasStore::toDomain);
  }

  public CanvasDocument requireLockedDocument(UUID canvasId) {
    Objects.requireNonNull(canvasId, "canvasId");
    return lockDocument(canvasId)
        .orElseThrow(
            () -> DomainException.notFound("canvas", "canvas document not found: " + canvasId));
  }

  /** 按 document → node 顺序加锁，并在读取归属后重新确认节点仍在该画布内。 */
  public Optional<CanvasDocument> lockDocumentForNode(UUID nodeId) {
    return nodeStore
        .findCanvasId(nodeId)
        .flatMap(this::lockDocument)
        .filter(document -> lockNode(document.id(), nodeId).isPresent());
  }

  public Map<UUID, String> findDocumentTitles(Collection<UUID> ids) {
    return documentStore.findByIds(ids).stream()
        .collect(Collectors.toMap(CanvasDocumentDO::getId, CanvasDocumentDO::getTitle));
  }

  public void renameDocument(UUID canvasId, String title) {
    if (documentStore.rename(canvasId, title) == 0) {
      throw DomainException.notFound("canvas");
    }
  }

  /** CAS-protected title update; the caller owns the document row lock and advances revision. */
  public boolean renameDocument(UUID canvasId, String title, long expectedRevision) {
    return documentStore.rename(canvasId, title, expectedRevision) == 1;
  }

  /** 在已持有 document 行锁的事务内推进 revision；返回是否命中预期值。 */
  @Transactional
  public boolean advanceRevision(UUID canvasId, long expectedRevision, long newRevision) {
    if (documentStore.advanceRevision(canvasId, expectedRevision, newRevision) != 1) {
      return false;
    }
    // revision 未真实变化时保持静默：不发布 revision 失效提示。
    if (newRevision != expectedRevision) {
      notifier.revisionChanged(canvasId, newRevision);
    }
    return true;
  }

  public void addNode(NodeRecord node) {
    if (nodeStore.insert(toData(node)) != 1) {
      throw new IllegalStateException("insert canvas node failed: " + node.id());
    }
  }

  public Optional<NodeRecord> findNode(UUID canvasId, UUID nodeId) {
    return nodeStore.findById(canvasId, nodeId).map(PostgresqlCanvasStore::toDomain);
  }

  public Optional<NodeRecord> lockNode(UUID canvasId, UUID nodeId) {
    return nodeStore.findByIdForUpdate(canvasId, nodeId).map(PostgresqlCanvasStore::toDomain);
  }

  public List<NodeRecord> listNodes(UUID canvasId) {
    List<NodeRecord> nodes = new ArrayList<>();
    for (CanvasNodeDO node : nodeStore.listByCanvas(canvasId)) {
      nodes.add(toDomain(node));
    }
    return List.copyOf(nodes);
  }

  /** 写入节点的名称、几何、分组与 Function 全行值。 */
  public boolean updateNode(NodeRecord node) {
    return nodeStore.update(toData(node)) == 1;
  }

  public boolean deleteNode(UUID canvasId, UUID nodeId) {
    return nodeStore.deleteById(canvasId, nodeId) == 1;
  }

  public void addGroup(CanvasGroup group) {
    if (groupStore.insert(toData(group)) != 1) {
      throw new IllegalStateException("insert canvas group failed: " + group.id());
    }
  }

  public List<CanvasGroup> listGroups(UUID canvasId) {
    List<CanvasGroup> groups = new ArrayList<>();
    for (CanvasGroupDO group : groupStore.listByCanvas(canvasId)) {
      groups.add(toDomain(group));
    }
    return List.copyOf(groups);
  }

  public boolean updateGroup(CanvasGroup group) {
    return groupStore.update(toData(group)) == 1;
  }

  public boolean deleteGroup(UUID canvasId, UUID groupId) {
    return groupStore.deleteById(canvasId, groupId) == 1;
  }

  public Optional<CommandDedup> findCommandDedup(UUID canvasId, UUID idempotencyKey) {
    return commandDedupStore
        .findById(canvasId, idempotencyKey)
        .map(PostgresqlCanvasStore::toDomain);
  }

  public void addCommandDedup(CommandDedup commandDedup) {
    if (commandDedupStore.insert(toData(commandDedup)) != 1) {
      throw new IllegalStateException("insert canvas command dedup failed");
    }
  }

  private static CanvasDocument toDomain(CanvasDocumentDO document) {
    return new CanvasDocument(
        document.getId(),
        document.getTitle(),
        document.getRevision(),
        document.getCreatedAt().toInstant(),
        document.getUpdatedAt().toInstant());
  }

  private static NodeRecord toDomain(CanvasNodeDO node) {
    return new NodeRecord(
        node.getId(),
        node.getCanvasId(),
        node.getName(),
        new CanvasTransform(node.getX(), node.getY(), node.getWidth(), node.getHeight()),
        node.getGroupId(),
        CanvasNodeFunctionJson.decode(node.getFunctionJson()));
  }

  private static CanvasNodeDO toData(NodeRecord node) {
    CanvasNodeDO data = new CanvasNodeDO();
    data.setId(node.id());
    data.setCanvasId(node.canvasId());
    data.setName(node.name());
    data.setX(node.transform().x());
    data.setY(node.transform().y());
    data.setWidth(node.transform().width());
    data.setHeight(node.transform().height());
    data.setGroupId(node.groupId());
    data.setFunctionJson(CanvasNodeFunctionJson.encode(node.function()));
    return data;
  }

  private static CanvasGroup toDomain(CanvasGroupDO group) {
    return new CanvasGroup(
        group.getId(),
        group.getCanvasId(),
        group.getTitle(),
        new CanvasTransform(group.getX(), group.getY(), group.getWidth(), group.getHeight()));
  }

  private static CanvasGroupDO toData(CanvasGroup group) {
    CanvasGroupDO data = new CanvasGroupDO();
    data.setId(group.id());
    data.setCanvasId(group.canvasId());
    data.setTitle(group.title());
    data.setX(group.transform().x());
    data.setY(group.transform().y());
    data.setWidth(group.transform().width());
    data.setHeight(group.transform().height());
    return data;
  }

  private static CommandDedup toDomain(CanvasCommandDedupDO commandDedup) {
    return new CommandDedup(
        commandDedup.getCanvasId(),
        commandDedup.getIdempotencyKey(),
        commandDedup.getRequestHash(),
        commandDedup.getAcceptedRevision());
  }

  private static CanvasCommandDedupDO toData(CommandDedup commandDedup) {
    CanvasCommandDedupDO data = new CanvasCommandDedupDO();
    data.setCanvasId(commandDedup.canvasId());
    data.setIdempotencyKey(commandDedup.idempotencyKey());
    data.setRequestHash(commandDedup.requestHash());
    data.setAcceptedRevision(commandDedup.acceptedRevision());
    return data;
  }
}
