package fun.fengwk.kkstudio.platform.environment.registry;

/** Shared owner eligibility predicate for queries that read an Environment route directly. */
public final class EnvironmentRouteOwnerSql {

  private EnvironmentRouteOwnerSql() {}

  public static String eligible(String routeAlias) {
    return """
        exists (
            select 1 from environment e join studio_user u on u.id = e.owner_user_id
            where e.id = %1$s.environment_id and e.deleted_at is null
              and u.disabled_at is null
              and u.reenabled_at is not distinct from %1$s.owner_reenabled_at
        )
        """
        .formatted(routeAlias);
  }
}
