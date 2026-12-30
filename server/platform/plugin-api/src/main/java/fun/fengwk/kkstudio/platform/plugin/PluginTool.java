package fun.fengwk.kkstudio.platform.plugin;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.common.result.ResultContent;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.ArraySchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 独立于 Harness 的插件工具，由已配置的插件实例按类型贡献。 */
public interface PluginTool extends PluginCapability {

  /** 返回 configure 期冻结的定义；名称在同一插件内唯一。 */
  Definition definition();

  /** 同步执行一次调用；可用中断取消等待，宿主不自动重试。 */
  Result execute(Request request) throws InterruptedException;

  record Definition(
      String name, String description, InputSchema inputSchema, Set<String> fileParameters) {

    public Definition(String name, String description, InputSchema inputSchema) {
      this(name, description, inputSchema, Set.of());
    }

    public Definition {
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException("name must not be blank");
      }
      if (description == null || description.isBlank()) {
        throw new IllegalArgumentException("description must not be blank");
      }
      Objects.requireNonNull(inputSchema, "inputSchema");
      fileParameters = Set.copyOf(fileParameters);
      for (String key : fileParameters) {
        var schema = inputSchema.properties().get(key);
        if (!(schema instanceof StringSchema)
            && !(schema instanceof ArraySchema array && array.items() instanceof StringSchema)) {
          throw new IllegalArgumentException(
              "file parameter must accept a resource URI or URI list");
        }
      }
    }
  }

  /** 操作标识用于关联资源；会话标识由宿主提供，无会话时为 null。 */
  record Request(String operationId, String argumentsJson, Long sessionId) {

    public Request {
      if (operationId == null || operationId.isBlank()) {
        throw new IllegalArgumentException("operationId must not be blank");
      }
      Objects.requireNonNull(argumentsJson, "argumentsJson");
      if (sessionId != null) {
        DecimalLongs.requirePositive(sessionId, "sessionId");
      }
    }
  }

  /** 稳定的结构化内容；预期的调用失败以 error 结果返回，正文会原样交给模型，因此不得包含凭据。 */
  record Result(List<ResultContent> contents, boolean error) {

    public Result {
      contents = List.copyOf(contents);
    }

    public static Result failure(String message) {
      return new Result(List.of(new TextResultContent(message)), true);
    }
  }
}
