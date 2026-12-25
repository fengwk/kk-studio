package fun.fengwk.kkstudio.platform.catalog.model;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** User-scoped JDBC persistence for stable Model identities and normalized group membership. */
@Repository
public class ModelRepository {

  private static final String COLUMNS =
      "m.id, m.owner_user_id, m.name, m.kind, m.provider_id, p.name provider_name, "
          + "m.upstream_model_id, m.description, m.config, m.version, "
          + "m.created_at, m.updated_at";
  private static final String FROM =
      " from model m left join provider p on p.owner_user_id = m.owner_user_id and p.id = m.provider_id";
  private static final RowMapper<Model> ROW_MAPPER =
      (rs, rowNum) ->
          new Model(
              rs.getObject("id", UUID.class),
              rs.getObject("owner_user_id", UUID.class),
              rs.getString("name"),
              ModelKind.valueOf(rs.getString("kind")),
              rs.getObject("provider_id", UUID.class),
              rs.getString("provider_name"),
              rs.getString("upstream_model_id"),
              rs.getString("description"),
              "MODEL".equals(rs.getString("kind")) ? rs.getString("config") : null,
              "GROUP".equals(rs.getString("kind")) ? rs.getString("config") : null,
              rs.getLong("version"),
              PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
              PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)),
              List.of());

  private final JdbcClient jdbcClient;
  private final BuiltinModelReferences builtinReferences;

  public ModelRepository(JdbcClient jdbcClient) {
    this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    this.builtinReferences = new BuiltinModelReferences(jdbcClient);
  }

  public List<Model> listAll(UUID ownerUserId) {
    return jdbcClient
        .sql("select " + COLUMNS + FROM + " where m.owner_user_id = :owner order by m.name")
        .param("owner", ownerUserId)
        .query(ROW_MAPPER)
        .list();
  }

  /** Provider compatibility reads do not acquire locks. */
  public List<Model> listByProvider(UUID ownerUserId, UUID providerId) {
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + FROM
                + " where m.owner_user_id = :owner and m.provider_id = :provider and m.kind = 'MODEL' order by m.name")
        .param("owner", ownerUserId)
        .param("provider", providerId)
        .query(ROW_MAPPER)
        .list();
  }

  /** Batched lookup by global model identity for response projection. */
  public List<Model> listByIds(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql("select " + COLUMNS + FROM + " where m.id in (:ids)")
        .param("ids", ids)
        .query(ROW_MAPPER)
        .list();
  }

  /** Ordered provider references of a group within the owner scope; provider may be unset. */
  public List<UUID> groupMemberProviderIds(UUID ownerUserId, UUID groupId) {
    return jdbcClient
        .sql(
            """
            select m.provider_id
            from model_group_member gm
            join model m on m.owner_user_id = gm.owner_user_id and m.id = gm.member_model_id
            where gm.owner_user_id = :owner and gm.group_model_id = :group
            order by gm.position
            """)
        .param("owner", ownerUserId)
        .param("group", groupId)
        .query((rs, rowNum) -> rs.getObject("provider_id", UUID.class))
        .list();
  }

  /** Batched member configurations per group in member order. */
  public Map<UUID, List<String>> groupMemberConfigs(Collection<UUID> groupIds) {
    if (groupIds.isEmpty()) {
      return Map.of();
    }
    return jdbcClient
        .sql(
            """
            select gm.group_model_id, m.config
            from model_group_member gm
            join model m on m.owner_user_id = gm.owner_user_id and m.id = gm.member_model_id
            where gm.group_model_id in (:groups)
            order by gm.group_model_id, gm.position
            """)
        .param("groups", groupIds)
        .query(
            (rs, rowNum) ->
                Map.entry(rs.getObject("group_model_id", UUID.class), rs.getString("config")))
        .list()
        .stream()
        .collect(
            Collectors.groupingBy(
                Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
  }

  public Model getById(UUID ownerUserId, UUID id) {
    return findById(ownerUserId, id, "");
  }

  public Model getByIdForShare(UUID ownerUserId, UUID id) {
    return findById(ownerUserId, id, " for share of m");
  }

  private Model findById(UUID ownerUserId, UUID id, String lockClause) {
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + FROM
                + " where m.owner_user_id = :owner and m.id = :id"
                + lockClause)
        .param("owner", ownerUserId)
        .param("id", id)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }

  public Model getByName(UUID ownerUserId, String name) {
    return findOne(ownerUserId, name, false);
  }

  public Model getByNameForUpdate(UUID ownerUserId, String name) {
    return findOne(ownerUserId, name, true);
  }

  List<Model> lockMembers(UUID ownerUserId, UUID groupId, List<String> names) {
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + FROM
                + """
                 where m.owner_user_id = :owner and m.kind = 'MODEL'
                   and (m.name in (:names) or m.id in (
                     select member_model_id from model_group_member
                     where owner_user_id = :owner and group_model_id = :group))
                 order by m.id for update of m
                """)
        .param("owner", ownerUserId)
        .param("group", groupId)
        .param("names", names)
        .query(ROW_MAPPER)
        .list();
  }

  /** Locks the GROUPs containing a member; callers already hold the member's row lock. */
  List<Model> lockGroupsOf(UUID ownerUserId, UUID memberId) {
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + FROM
                + """
                 where m.owner_user_id = :owner and m.id in (
                     select group_model_id from model_group_member
                     where owner_user_id = :owner and member_model_id = :member)
                 order by m.id for update of m
                """)
        .param("owner", ownerUserId)
        .param("member", memberId)
        .query(ROW_MAPPER)
        .list();
  }

  /** Locks a Config Sync batch's existing MODELs before any GROUPs. */
  public List<Model> lockReferences(UUID ownerUserId, List<String> names) {
    if (names.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + FROM
                + " where m.owner_user_id = :owner and m.name in (:names)"
                + " order by (m.kind = 'GROUP'), m.id for update of m")
        .param("owner", ownerUserId)
        .param("names", names)
        .query(ROW_MAPPER)
        .list();
  }

  public boolean create(UUID ownerUserId, Model model) {
    return jdbcClient
            .sql(
                """
        insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, description,
            config, version)
        values (:id, :owner, :name, :kind, :provider, :modelId, :description,
            cast(:config as jsonb), 0)
        """)
            .param("id", model.id())
            .param("owner", ownerUserId)
            .param("name", model.name())
            .param("kind", model.kind().name())
            .param("provider", model.providerId())
            .param("modelId", model.modelId())
            .param("description", model.description())
            .param(
                "config",
                model.kind() == ModelKind.GROUP ? model.groupConfigJson() : model.configJson())
            .update()
        == 1;
  }

  public boolean updateByName(UUID ownerUserId, Model model, long expectedVersion) {
    boolean updated =
        jdbcClient
                .sql(
                    """
        update model set name = :name, provider_id = :provider, upstream_model_id = :modelId,
            description = :description, config = cast(:config as jsonb),
            updated_at = greatest(updated_at, current_timestamp),
            version = version + 1
        where owner_user_id = :owner and id = :id and version = :expected
        """)
                .param("name", model.name())
                .param("provider", model.providerId())
                .param("modelId", model.modelId())
                .param("description", model.description())
                .param(
                    "config",
                    model.kind() == ModelKind.GROUP ? model.groupConfigJson() : model.configJson())
                .param("owner", ownerUserId)
                .param("id", model.id())
                .param("expected", expectedVersion)
                .update()
            == 1;
    return updated;
  }

  public boolean deleteByName(UUID ownerUserId, String name, long expectedVersion) {
    return jdbcClient
            .sql(
                "delete from model where owner_user_id = :owner and name = :name and version = :expected")
            .param("owner", ownerUserId)
            .param("name", name)
            .param("expected", expectedVersion)
            .update()
        == 1;
  }

  public void replaceGroupMembers(
      UUID ownerUserId, UUID groupId, List<UUID> memberIds, List<String> variants) {
    jdbcClient
        .sql(
            "delete from model_group_member where owner_user_id = :owner and group_model_id = :group")
        .param("owner", ownerUserId)
        .param("group", groupId)
        .update();
    for (int i = 0; i < memberIds.size(); i++) {
      jdbcClient
          .sql(
              "insert into model_group_member (group_model_id, position, owner_user_id, member_model_id, variant) values (:group, :position, :owner, :member, :variant)")
          .param("group", groupId)
          .param("position", i)
          .param("owner", ownerUserId)
          .param("member", memberIds.get(i))
          .param("variant", variants.get(i))
          .update();
    }
  }

  public List<ModelGroupMemberDTO> listGroupMembers(UUID ownerUserId, UUID groupId) {
    return jdbcClient
        .sql(
            """
        select m.name model_name, gm.variant from model_group_member gm
        join model m on m.owner_user_id = gm.owner_user_id and m.id = gm.member_model_id
        where gm.owner_user_id = :owner and gm.group_model_id = :group order by gm.position
        """)
        .param("owner", ownerUserId)
        .param("group", groupId)
        .query(
            (rs, row) -> {
              ModelGroupMemberDTO dto = new ModelGroupMemberDTO();
              dto.setModelName(rs.getString("model_name"));
              dto.setVariant(rs.getString("variant"));
              return dto;
            })
        .list();
  }

  public boolean hasAgents(UUID ownerUserId, UUID modelId) {
    return builtinReferences.hasAgents(ownerUserId, modelId);
  }

  public boolean hasGroupsReferencing(UUID ownerUserId, UUID modelId) {
    return jdbcClient
        .sql(
            "select exists(select 1 from model_group_member where owner_user_id = :owner and member_model_id = :id)")
        .param("owner", ownerUserId)
        .param("id", modelId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasVariantReferences(UUID ownerUserId, UUID modelId, String variant) {
    if (builtinReferences.hasVariant(ownerUserId, modelId, variant)) {
      return true;
    }
    return jdbcClient
        .sql(
            "select exists(select 1 from model_group_member where owner_user_id = :owner and member_model_id = :id and variant = :variant)")
        .param("owner", ownerUserId)
        .param("id", modelId)
        .param("variant", variant)
        .query(Boolean.class)
        .single();
  }

  private Model findOne(UUID ownerUserId, String name, boolean forUpdate) {
    return jdbcClient
        .sql(
            "select "
                + COLUMNS
                + FROM
                + " where m.owner_user_id = :owner and m.name = :name"
                + (forUpdate ? " for update of m" : ""))
        .param("owner", ownerUserId)
        .param("name", name)
        .query(ROW_MAPPER)
        .optional()
        .orElse(null);
  }
}
