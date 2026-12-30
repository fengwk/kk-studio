package fun.fengwk.kkstudio.platform.catalog;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.TestIds;

/** Minimal skill library rows for tests that only need selectable skills. */
public final class SkillTestData {
  private SkillTestData() {}

  public static Long insertSkill(JdbcClient jdbc, Long owner, String name) {
    Long id = TestIds.next();
    Long repository = TestIds.next();
    Long blob = TestIds.next();
    String hex = id.toString().replace("-", "");
    jdbc.sql(
            "insert into skill_repository(id,owner_user_id,repository,branch,commit_id)"
                + " values (:id,:owner,:repository,'main',:commit)")
        .param("id", repository)
        .param("owner", owner)
        .param("repository", "https://git.example.com/" + repository)
        .param("commit", "0".repeat(40))
        .update();
    jdbc.sql(
            "insert into storage_blob(id,sha256,size_bytes,media_type,ref_count)"
                + " values (:id,:sha256,1,'application/zip',1)")
        .param("id", blob)
        .param("sha256", hex + hex)
        .update();
    jdbc.sql(
            "insert into skill(id,owner_user_id,repository_id,path,name,description,blob_id)"
                + " values (:id,:owner,:repository,'.',:name,'test skill',:blob)")
        .param("id", id)
        .param("owner", owner)
        .param("repository", repository)
        .param("name", name)
        .param("blob", blob)
        .update();
    return id;
  }
}
