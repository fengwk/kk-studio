package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Snapshot;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 按所有者隔离的技能库持久化；全部写入都要求调用方先取得 {@link #lockLibrary}。 */
@Repository
class SkillLibraryStore {

  private static final String REPOSITORY_SQL =
      "select id, repository, branch, access_token, commit_id, version, created_at, updated_at"
          + " from skill_repository where owner_user_id = :owner";
  private static final RowMapper<StoredSkillRepository> REPOSITORY =
      (rs, row) ->
          new StoredSkillRepository(
              rs.getObject("id", UUID.class),
              rs.getString("repository"),
              rs.getString("branch"),
              rs.getString("access_token"),
              rs.getString("commit_id"),
              rs.getLong("version"),
              PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
              PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

  private final JdbcClient jdbc;

  SkillLibraryStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** 串行化同一所有者的技能库写入，直到事务结束。 */
  void lockLibrary(UUID owner) {
    jdbc.sql(
            "select true from pg_advisory_xact_lock(hashtextextended('skill-library:' || :owner, 0))")
        .param("owner", owner.toString())
        .query(Boolean.class)
        .single();
  }

  List<StoredSkillRepository> repositories(UUID owner) {
    return jdbc.sql(REPOSITORY_SQL + " order by repository")
        .param("owner", owner)
        .query(REPOSITORY)
        .list();
  }

  Optional<StoredSkillRepository> repository(UUID owner, UUID id) {
    return jdbc.sql(REPOSITORY_SQL + " and id = :id")
        .param("owner", owner)
        .param("id", id)
        .query(REPOSITORY)
        .optional();
  }

  boolean repositoryExists(UUID owner, String repository) {
    return jdbc.sql(
            "select exists(select 1 from skill_repository"
                + " where owner_user_id = :owner and repository = :repository)")
        .param("owner", owner)
        .param("repository", repository)
        .query(Boolean.class)
        .single();
  }

  void insertRepository(UUID owner, UUID id, Snapshot snapshot, @Nullable String accessToken) {
    jdbc.sql(
            """
            insert into skill_repository (
                id, owner_user_id, repository, branch, access_token, commit_id
            ) values (:id, :owner, :repository, :branch, :accessToken, :commitId)
            """)
        .param("id", id)
        .param("owner", owner)
        .param("repository", snapshot.repository())
        .param("branch", snapshot.branch())
        .param("accessToken", accessToken)
        .param("commitId", snapshot.commit())
        .update();
  }

  /** 地址不可修改，只更新分支、令牌与提交。 */
  void updateRepository(UUID owner, UUID id, Snapshot snapshot, @Nullable String accessToken) {
    jdbc.sql(
            """
            update skill_repository
            set branch = :branch, access_token = :accessToken, commit_id = :commitId,
                version = version + 1, updated_at = greatest(updated_at, current_timestamp)
            where owner_user_id = :owner and id = :id
            """)
        .param("branch", snapshot.branch())
        .param("accessToken", accessToken)
        .param("commitId", snapshot.commit())
        .param("owner", owner)
        .param("id", id)
        .update();
  }

  void deleteRepository(UUID owner, UUID id) {
    jdbc.sql("delete from skill_repository where owner_user_id = :owner and id = :id")
        .param("owner", owner)
        .param("id", id)
        .update();
  }

  /** 所有者的全部技能，按路径排序。 */
  List<StoredSkill> skills(UUID owner) {
    return jdbc.sql(
            """
            select id, repository_id, path, name, description, blob_id
            from skill where owner_user_id = :owner order by path
            """)
        .param("owner", owner)
        .query(StoredSkill.class)
        .list();
  }

  void insertSkill(UUID owner, UUID repositoryId, Candidate candidate, UUID blobId) {
    jdbc.sql(
            """
            insert into skill (id, owner_user_id, repository_id, path, name, description, blob_id)
            values (:id, :owner, :repositoryId, :path, :name, :description, :blobId)
            """)
        .param("id", UUID.randomUUID())
        .param("owner", owner)
        .param("repositoryId", repositoryId)
        .param("path", candidate.path())
        .param("name", candidate.name())
        .param("description", candidate.description())
        .param("blobId", blobId)
        .update();
  }

  void updateSkill(UUID owner, UUID id, Candidate candidate, UUID blobId) {
    jdbc.sql(
            """
            update skill
            set name = :name, description = :description, blob_id = :blobId,
                updated_at = greatest(updated_at, current_timestamp)
            where owner_user_id = :owner and id = :id
            """)
        .param("name", candidate.name())
        .param("description", candidate.description())
        .param("blobId", blobId)
        .param("owner", owner)
        .param("id", id)
        .update();
  }

  /** 与 Agent 写入一致，按 ID 顺序锁定。 */
  void lockAgents(UUID owner, Collection<UUID> agentIds) {
    lockRows("select id from agent", owner, agentIds);
  }

  /** 阻止新的引用写入，并等待已写入引用的事务结束。 */
  void lockSkills(UUID owner, Collection<UUID> skillIds) {
    lockRows("select id from skill", owner, skillIds);
  }

  /** 未删除的引用 Agent，按名称排序。 */
  List<AgentReference> references(UUID owner, Collection<UUID> skillIds) {
    return jdbc.sql(
            """
            select r.skill_id, a.id as agent_id, a.name as agent_name
            from agent_skill r
            join agent a on a.owner_user_id = r.owner_user_id and a.id = r.agent_id
            where r.owner_user_id = :owner and r.skill_id = any(:skillIds)
              and a.deleted_at is null
            order by a.name_key, a.id
            """)
        .param("owner", owner)
        .param("skillIds", array(skillIds))
        .query(AgentReference.class)
        .list();
  }

  /** 从 Agent 中去掉技能、推进这些 Agent 的版本并删除技能行；Blob 引用由调用方释放。 */
  void deleteSkills(UUID owner, Collection<UUID> skillIds, Collection<UUID> agentIds) {
    jdbc.sql("delete from agent_skill where owner_user_id = :owner and skill_id = any(:ids)")
        .param("owner", owner)
        .param("ids", array(skillIds))
        .update();
    jdbc.sql(
            """
            update agent
            set version = version + 1, updated_at = greatest(updated_at, current_timestamp)
            where owner_user_id = :owner and id = any(:ids)
            """)
        .param("owner", owner)
        .param("ids", array(agentIds))
        .update();
    jdbc.sql("delete from skill where owner_user_id = :owner and id = any(:ids)")
        .param("owner", owner)
        .param("ids", array(skillIds))
        .update();
  }

  private void lockRows(String select, UUID owner, Collection<UUID> ids) {
    jdbc.sql(select + " where owner_user_id = :owner and id = any(:ids) order by id for update")
        .param("owner", owner)
        .param("ids", array(ids))
        .query(UUID.class)
        .list();
  }

  private static SqlArrayValue array(Collection<UUID> ids) {
    return new SqlArrayValue("uuid", ids.toArray());
  }

  record AgentReference(UUID skillId, UUID agentId, String agentName) {}
}
