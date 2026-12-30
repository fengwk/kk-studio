package fun.fengwk.kkstudio.platform.catalog.skill;

/** 已有包更新；在持有包行锁的写事务中同步通知引用环境。 */
public record SkillLibraryChanged(Long ownerUserId, Long packageId) {}
