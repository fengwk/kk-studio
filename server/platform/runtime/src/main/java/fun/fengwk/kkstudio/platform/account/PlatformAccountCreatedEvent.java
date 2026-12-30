package fun.fengwk.kkstudio.platform.account;

/** Published synchronously after inserting an account, before transaction commit. */
public record PlatformAccountCreatedEvent(Long userId) {}
