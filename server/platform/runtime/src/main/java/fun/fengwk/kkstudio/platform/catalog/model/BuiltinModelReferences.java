package fun.fengwk.kkstudio.platform.catalog.model;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Objects;
import java.util.UUID;

/** Owner-scoped reference checks for Builtin Agent default models and variants. */
public final class BuiltinModelReferences {

  private final JdbcClient jdbcClient;

  public BuiltinModelReferences(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
  }

  public boolean hasAgents(UUID ownerUserId, UUID modelId) {
    return jdbcClient
        .sql(
            "select exists(select 1 from agent where owner_user_id = :owner and default_model_id = :id)")
        .param("owner", ownerUserId)
        .param("id", modelId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasVariant(UUID ownerUserId, UUID modelId, String variant) {
    return jdbcClient
        .sql(
            """
        select exists (
          select 1 from agent
          where owner_user_id = :owner and default_model_id = :id and config ->> 'variant' = :variant
        )
        """)
        .param("owner", ownerUserId)
        .param("id", modelId)
        .param("variant", variant)
        .query(Boolean.class)
        .single();
  }
}
