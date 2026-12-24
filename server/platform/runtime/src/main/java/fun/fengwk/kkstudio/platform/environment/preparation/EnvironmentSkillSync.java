package fun.fengwk.kkstudio.platform.environment.preparation;

import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.List;
import java.util.UUID;

/** 环境技能同步能力：按宿主当前允许集合安装或删除技能，并在需要时刷新已安装版本。 */
public interface EnvironmentSkillSync {

  /** 一次完整安装的快照。 */
  record Installed(UUID id, String name, String sha256, long size) {}

  /**
   * 同步已就绪宿主上的技能。
   *
   * @param refreshInstalled 同时更新仍然允许且已安装的技能
   * @return 同步后的完整安装列表
   */
  List<Installed> sync(HostStamp stamp, List<UUID> required, boolean refreshInstalled);
}
