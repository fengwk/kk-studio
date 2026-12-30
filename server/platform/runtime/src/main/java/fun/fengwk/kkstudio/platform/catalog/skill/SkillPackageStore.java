package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO;
import fun.fengwk.kkstudio.platform.secret.SecretConfiguredDTO;

import java.util.List;
import java.util.Map;

@Repository
class SkillPackageStore {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String SELECT = "select * from skill_package where owner_user_id=:owner";
  private static final RowMapper<Stored> ROW =
      (rs, n) -> {
        String token = rs.getString("access_token");
        Map<String, String> env = JSON.readValue(rs.getString("env"), new TypeReference<>() {});
        var dto =
            new SkillPackageDTO(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("repository"),
                rs.getString("branch"),
                rs.getString("commit_id"),
                new SecretConfiguredDTO(token != null),
                List.of((String[]) rs.getArray("include_patterns").getArray()),
                env.keySet().stream().sorted().toList(),
                rs.getLong("version"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
        return new Stored(dto, token, env, rs.getLong("blob_id"));
      };

  record Stored(SkillPackageDTO dto, @Nullable String token, Map<String, String> env, Long blobId) {
    @Override
    public String toString() {
      return "Stored[id=" + dto.id() + "]";
    }
  }

  private final JdbcClient jdbc;

  SkillPackageStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** 同一所有者的唯一键变更先串行化，避免删除和同名创建之间倒置包锁与 Blob 锁。 */
  void lockOwner(Long owner) {
    jdbc.sql(
            "select true from pg_advisory_xact_lock(hashtextextended('skill-package:' || :owner, 0))")
        .param("owner", owner.toString())
        .query(Boolean.class)
        .single();
  }

  List<SkillPackageDTO> list(Long owner) {
    return jdbc.sql(SELECT + " order by name").param("owner", owner).query(ROW).list().stream()
        .map(Stored::dto)
        .toList();
  }

  Stored require(Long owner, Long id, boolean lock) {
    return jdbc.sql(SELECT + " and id=:id" + (lock ? " for update" : ""))
        .param("owner", owner)
        .param("id", id)
        .query(ROW)
        .optional()
        .orElseThrow(() -> DomainException.notFound("skill_package"));
  }

  SkillPackageDTO write(
      Long owner,
      Long id,
      boolean create,
      String name,
      String description,
      SkillSource.Snapshot snapshot,
      @Nullable String token,
      List<String> patterns,
      Map<String, String> env,
      Long blob) {
    String sql =
        create
            ? """
        insert into skill_package(id,owner_user_id,name,description,repository,branch,commit_id,access_token,include_patterns,env,blob_id)
        values(:id,:owner,:name,:description,:repository,:branch,:commit,:token,:patterns,cast(:env as jsonb),:blob) returning *
        """
            : """
        update skill_package set name=:name,description=:description,branch=:branch,commit_id=:commit,access_token=:token,
            include_patterns=:patterns,env=cast(:env as jsonb),blob_id=:blob,version=version+1,updated_at=current_timestamp
        where id=:id and owner_user_id=:owner and repository=:repository returning *
        """;
    return jdbc.sql(sql)
        .param("id", id)
        .param("owner", owner)
        .param("name", name)
        .param("description", description)
        .param("repository", snapshot.repository())
        .param("branch", snapshot.branch())
        .param("commit", snapshot.commit())
        .param("token", token)
        .param("patterns", new SqlArrayValue("text", patterns.toArray()))
        .param("env", JSON.writeValueAsString(env))
        .param("blob", blob)
        .query(ROW)
        .single()
        .dto();
  }

  void delete(Long owner, Long id) {
    if (jdbc.sql("delete from skill_package where owner_user_id=:owner and id=:id")
            .param("owner", owner)
            .param("id", id)
            .update()
        != 1) {
      throw DomainException.notFound("skill_package");
    }
  }
}
