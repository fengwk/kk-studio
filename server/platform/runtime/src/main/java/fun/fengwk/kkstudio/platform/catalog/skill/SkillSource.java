package fun.fengwk.kkstudio.platform.catalog.skill;

import org.jspecify.annotations.Nullable;

import java.util.List;

/** 从 Git 仓库读取某个分支当前提交中的全部技能。 */
public interface SkillSource {

  /**
   * 每次都访问远端；不缓存，也不保留本地文件。
   *
   * <p>输入不合规、仓库不可用或内容不安全时抛出 {@code DomainException}；消息可直接展示，不含令牌。
   *
   * @param repository GitHub {@code owner/repo}、HTTPS 或 SSH 仓库地址
   * @param branch 分支短名；为空时使用远端默认分支
   * @param token 私有仓库的访问令牌；为空时匿名访问
   */
  Snapshot read(String repository, @Nullable String branch, @Nullable String token);

  /**
   * 一个提交的技能集合。
   *
   * @param repository 规范化的 HTTPS 地址
   * @param branch 实际读取的分支短名
   * @param skills 按路径排序；仓库没有技能时为空
   */
  record Snapshot(String repository, String branch, String commit, List<Candidate> skills) {

    public Snapshot {
      skills = List.copyOf(skills);
    }
  }

  /**
   * 一个技能。
   *
   * @param path 仓库内的技能目录；{@code .} 表示仓库根目录
   * @param files 已校验的普通文件，路径相对技能根目录
   */
  record Candidate(String path, String name, String description, List<SourceFile> files) {}

  record SourceFile(String path, boolean executable, byte[] content) {}
}
