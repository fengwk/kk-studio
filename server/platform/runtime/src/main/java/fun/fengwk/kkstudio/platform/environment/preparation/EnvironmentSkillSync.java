package fun.fengwk.kkstudio.platform.environment.preparation;

import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;

import java.util.List;

/** 环境技能包同步能力。 */
public interface EnvironmentSkillSync {

  /** 一次完整安装的快照。 */
  record Installed(Long id, String name, String sha256, long size) {}

  /** 按环境当前绑定的完整计划安装、更新和移除技能包。 */
  List<Installed> sync(HostStamp stamp);
}
