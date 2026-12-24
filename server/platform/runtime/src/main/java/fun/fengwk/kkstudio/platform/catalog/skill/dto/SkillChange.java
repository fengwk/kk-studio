package fun.fengwk.kkstudio.platform.catalog.skill.dto;

/** 上游提交与技能库当前内容的差异。 */
public enum SkillChange {
  /** 上游可选，技能库中没有。 */
  AVAILABLE,
  UNCHANGED,
  CHANGED,
  /** 技能库中有，上游已经没有；保存后会删除。 */
  REMOVED
}
