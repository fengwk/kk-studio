package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Snapshot;
import fun.fengwk.kkstudio.platform.persistence.PostgresJdbcTypes;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 按所有者隔离的技能库持久化；全部写入都要求调用方先取得 {@link #lockLibrary}。 */
@Repository
public class SkillLibraryStore {

  private static final String REPOSITORY_SQL =
      "select id, repository, branch, access_token, commit_id, version, created_at, updated_at"
          + " from skill_repository where owner_user_id = :owner";
  private static final RowMapper<StoredSkillRepository> REPOSITORY =
      (rs, row) ->
          new StoredSkillRepository(
              rs.getObject("id", Long.class),
              rs.getString("repository"),
              rs.getString("branch"),
              rs.getString("access_token"),
              rs.getString("commit_id"),
              rs.getLong("version"),
              PostgresJdbcTypes.toInstant(rs.getObject("created_at", OffsetDateTime.class)),
              PostgresJdbcTypes.toInstant(rs.getObject("updated_at", OffsetDateTime.class)));

  private final JdbcClient jdbc;

  private final IdGenerator idGenerator;

  public SkillLibraryStore(JdbcClient jdbc, IdGenerator idGenerator) {
    this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    this.jdbc = jdbc;
  }

  /** 串行化同一所有者的技能库写入，直到事务结束。 */
  public void lockLibrary(Long owner) {
    jdbc.sql(
            "select true from pg_advisory_xact_lock(hashtextextended('skill-library:' || :owner, 0))")
        .param("owner", owner.toString())
        .query(Boolean.class)
        .single();
  }

  public List<StoredSkillRepository> repositories(Long owner) {
    return jdbc.sql(REPOSITORY_SQL + " order by repository")
        .param("owner", owner)
        .query(REPOSITORY)
        .list();
  }

  public Optional<StoredSkillRepository> repository(Long owner, Long id) {
    return jdbc.sql(REPOSITORY_SQL + " and id = :id")
        .param("owner", owner)
        .param("id", id)
        .query(REPOSITORY)
        .optional();
  }

  public boolean repositoryExists(Long owner, String repository) {
    return jdbc.sql(
            "select exists(select 1 from skill_repository"
                + " where owner_user_id = :owner and repository = :repository)")
        .param("owner", owner)
        .param("repository", repository)
        .query(Boolean.class)
        .single();
  }

  public void insertRepository(
      Long owner, Long id, Snapshot snapshot, @Nullable String accessToken) {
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
  public void updateRepository(
      Long owner, Long id, Snapshot snapshot, @Nullable String accessToken) {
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

  public void deleteRepository(Long owner, Long id) {
    jdbc.sql("delete from skill_repository where owner_user_id = :owner and id = :id")
        .param("owner", owner)
        .param("id", id)
        .update();
  }

  /** 所有者的全部技能，按路径排序。 */
  public List<StoredSkill> skills(Long owner) {
    return jdbc.sql(
            """
            select id, repository_id, path, name, description, blob_id
            from skill where owner_user_id = :owner order by path
            """)
        .param("owner", owner)
        .query(StoredSkill.class)
        .list();
  }

  public void insertSkill(Long owner, Long repositoryId, Candidate candidate, Long blobId) {
    jdbc.sql(
            """
            insert into skill (id, owner_user_id, repository_id, path, name, description, blob_id)
            values (:id, :owner, :repositoryId, :path, :name, :description, :blobId)
            """)
        .param("id", idGenerator.nextId())
        .param("owner", owner)
        .param("repositoryId", repositoryId)
        .param("path", candidate.path())
        .param("name", candidate.name())
        .param("description", candidate.description())
        .param("blobId", blobId)
        .update();
  }

  public void updateSkill(Long owner, Long id, Candidate candidate, Long blobId) {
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

  /** 阻止新的引用写入，并等待已写入引用的事务结束。 */
  public void lockSkills(Long owner, Collection<Long> skillIds) {
    lockRows("select id from skill", owner, skillIds);
  }

  /** 删除技能行；Agent 侧引用与版本推进由 Agent 仓储完成，Blob 引用由调用方释放。 */
  public void deleteSkills(Long owner, Collection<Long> skillIds) {
    jdbc.sql("delete from skill where owner_user_id = :owner and id = any(:ids)")
        .param("owner", owner)
        .param("ids", array(skillIds))
        .update();
  }

  private void lockRows(String select, Long owner, Collection<Long> ids) {
    jdbc.sql(select + " where owner_user_id = :owner and id = any(:ids) order by id for update")
        .param("owner", owner)
        .param("ids", array(ids))
        .query(Long.class)
        .list();
  }

  private static SqlArrayValue array(Collection<Long> ids) {
    return new SqlArrayValue("bigint", ids.toArray());
  }
}
