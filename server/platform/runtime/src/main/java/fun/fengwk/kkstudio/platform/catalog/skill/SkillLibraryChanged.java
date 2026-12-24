package fun.fengwk.kkstudio.platform.catalog.skill;

import java.util.UUID;

/**
 * 技能库变更事件；在写入事务内发布，消费方应在提交后处理。
 *
 * @param refreshInstalled 已保存技能的内容有更新，环境需要刷新已安装的副本；否则只需清理
 */
public record SkillLibraryChanged(UUID ownerUserId, boolean refreshInstalled) {}
