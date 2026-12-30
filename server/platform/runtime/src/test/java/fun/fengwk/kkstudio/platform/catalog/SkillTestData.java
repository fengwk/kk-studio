package fun.fengwk.kkstudio.platform.catalog;

import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.TestIds;

/** A selectable skill package backed by a referenced ZIP blob. */
public final class SkillTestData {
  private SkillTestData() {}

  public static Long insertSkill(JdbcClient jdbc, Long owner, String name) {
    Long id = TestIds.next();
    Long blob = TestIds.next();
    jdbc.sql(
            "insert into storage_blob(id,sha256,size_bytes,media_type,ref_count)"
                + " values (:id,:sha256,1,'application/zip',1)")
        .param("id", blob)
        .param("sha256", "%064x".formatted(blob))
        .update();
    jdbc.sql(
            "insert into skill_package(id,owner_user_id,repository,branch,commit_id,name,blob_id)"
                + " values (:id,:owner,:repository,'main',:commit,:name,:blob)")
        .param("id", id)
        .param("owner", owner)
        .param("repository", "https://git.example.com/" + id)
        .param("commit", "0".repeat(40))
        .param("name", name)
        .param("blob", blob)
        .update();
    return id;
  }
}
