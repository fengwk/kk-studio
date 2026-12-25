package fun.fengwk.kkstudio.harness.api.tool;

/**
 * 内置工具中需要被识别的身份。
 *
 * <p>Contributor 用这些名称注册工具；Runtime、历史映射与参数规范化按冻结的 {@link ContributorBinding} 或 durable 元数据识别同一工具，
 * 不依赖工具实现。
 */
public final class BuiltinTools {

  /** 内置 Contributor 标识，在目录内全局唯一，模型与客户端都无法改写。 */
  public static final String CONTRIBUTOR_ID = "builtin";

  /** 统一读取工具。 */
  public static final String READ = "read";

  /** 文件写入工具。 */
  public static final String WRITE = "write";

  /** 文件编辑工具。 */
  public static final String EDIT = "edit";

  /** 内容检索工具。 */
  public static final String GREP = "grep";

  /** 路径查找工具。 */
  public static final String FIND = "find";

  /** 跳转定义 LSP 工具。 */
  public static final String LSP_GOTO_DEFINITION = "lsp_goto_definition";

  /** 工作区符号搜索 LSP 工具。 */
  public static final String LSP_WORKSPACE_SYMBOLS = "lsp_workspace_symbols";

  /** Java 反编译 LSP 工具。 */
  public static final String LSP_JAVA_DECOMPILE = "lsp_java_decompile";

  /** 人工输入工具。 */
  public static final String ASK_USER = "ask_user";

  /** 命令执行工具，可在前台或后台运行。 */
  public static final String SHELL = "shell";

  /** 子代理委派工具。 */
  public static final String TASK = "task";

  private BuiltinTools() {}
}
