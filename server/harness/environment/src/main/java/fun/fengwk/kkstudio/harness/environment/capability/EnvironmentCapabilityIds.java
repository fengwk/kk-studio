package fun.fengwk.kkstudio.harness.environment.capability;

/** 固定 Environment Capability 的原子 canonical 身份。 */
public final class EnvironmentCapabilityIds {

  public static final EnvironmentCapabilityId FS_READ = new EnvironmentCapabilityId("fs.read");
  public static final EnvironmentCapabilityId FS_WRITE = new EnvironmentCapabilityId("fs.write");
  public static final EnvironmentCapabilityId FS_EDIT = new EnvironmentCapabilityId("fs.edit");

  /** 内部只读审查能力，不向模型注册为工具。 */
  public static final EnvironmentCapabilityId FS_EDIT_PREVIEW =
      new EnvironmentCapabilityId("fs.edit.preview");

  public static final EnvironmentCapabilityId FS_WRITE_PREVIEW =
      new EnvironmentCapabilityId("fs.write.preview");

  public static final EnvironmentCapabilityId PROCESS_EXEC =
      new EnvironmentCapabilityId("process.exec");
  public static final EnvironmentCapabilityId FS_GREP = new EnvironmentCapabilityId("fs.grep");

  /** 搜索需显式提供 pattern；能力身份区分参数契约，防止端点错配时忽略筛选。 */
  public static final EnvironmentCapabilityId FS_FIND_FILES =
      new EnvironmentCapabilityId("fs.find-files");

  public static final EnvironmentCapabilityId LSP_GOTO_DEFINITION =
      new EnvironmentCapabilityId("lsp.goto-definition");
  public static final EnvironmentCapabilityId LSP_WORKSPACE_SYMBOLS =
      new EnvironmentCapabilityId("lsp.workspace-symbols");
  public static final EnvironmentCapabilityId LSP_JAVA_DECOMPILE =
      new EnvironmentCapabilityId("lsp.java-decompile");
  public static final EnvironmentCapabilityId AGENT_CONTEXT =
      new EnvironmentCapabilityId("agent.context");

  /** Read-only directory selection on the Environment host; not a model tool. */
  public static final EnvironmentCapabilityId HOST_DIRECTORIES =
      new EnvironmentCapabilityId("host.directories");

  private EnvironmentCapabilityIds() {}
}
