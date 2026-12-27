package fun.fengwk.kkstudio.platform.catalog.model;

import java.util.UUID;

/**
 * {@code model_group_member} 的一行有序成员读投影：关系键 {@code modelId} 与展示用逻辑名 {@code modelName} 分开保存。
 *
 * <p>顺序由查询的 {@code position} 决定；写入或展示映射不得把 {@code modelName} 当作关系键写回。
 */
public record ModelGroupMember(UUID modelId, String modelName, String variant) {}
