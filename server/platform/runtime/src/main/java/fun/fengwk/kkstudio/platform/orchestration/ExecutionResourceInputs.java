package fun.fengwk.kkstudio.platform.orchestration;

/** Composable, credential-free platform projections for execution discovery read models. */
public final class ExecutionResourceInputs {
  private ExecutionResourceInputs() {}

  /** Inputs: :actor and app-qualified agent_shares(id, owner_id), possibly empty. */
  public static final String AGENTS =
      """
      select a.id, a.name, a.owner_user_id as owner_id, a.environment_id,
             a.driver, left(a.description, 256) as description,
             char_length(a.description) > 256 as description_truncated
      from (
        select id, name, owner_user_id, environment_id, driver, description, deleted_at
          from agent where owner_user_id = :actor
        union all
        select a.id, a.name, a.owner_user_id, a.environment_id, a.driver, a.description, a.deleted_at
          from agent_shares s join agent a on (a.id, a.owner_user_id) = (s.id, s.owner_id)
          where s.owner_id <> :actor
      ) a join user_account u on u.id = a.owner_user_id
      where a.deleted_at is null and u.disabled_at is null
      """;

  /** Inputs: :actor and app-qualified environment_shares(id, owner_id), possibly empty. */
  public static final String ENVIRONMENTS =
      """
      select e.id, e.name, e.owner_user_id as owner_id
      from (
        select id, name, owner_user_id, deleted_at from environment where owner_user_id = :actor
        union all
        select e.id, e.name, e.owner_user_id, e.deleted_at
          from environment_shares s join environment e on (e.id, e.owner_user_id) = (s.id, s.owner_id)
          where s.owner_id <> :actor
      ) e join user_account u on u.id = e.owner_user_id
      where e.deleted_at is null and u.disabled_at is null
      """;

  public static final String ACCOUNT =
      """
      select id, username from user_account where id = :actor and disabled_at is null
      """;
}
