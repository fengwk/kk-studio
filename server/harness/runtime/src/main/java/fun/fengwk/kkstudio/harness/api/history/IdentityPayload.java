package fun.fengwk.kkstudio.harness.api.history;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * 携带冻结控制身份与所属 Thread 的不可变锚点 Entry（模型回合起点或原生启动/终止事实）。
 *
 * <p>{@code identity} 持久化为控制授权 UUID 引用；JSON 编解码与授权快照解析按引用恢复。
 */
public interface IdentityPayload {
  @Nullable TurnIdentity identity();

  UUID ownerThreadId();
}
