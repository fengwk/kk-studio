package fun.fengwk.kkstudio.platform.catalog.definition;

import lombok.Builder;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/** Mutually exclusive driver configuration stored on one Catalog Agent row. */
public sealed interface AgentConfig {

  String driver();

  @Builder
  record Builtin(
      @Nullable UUID defaultModelId,
      @Nullable String systemPrompt,
      @Nullable String variant,
      List<String> tools)
      implements AgentConfig {

    public Builtin {
      tools = tools == null ? List.of() : List.copyOf(tools);
    }

    @Override
    public String driver() {
      return "builtin";
    }
  }

  @Builder
  record Local(
      @Nullable UUID environmentId,
      @Nullable String runtime,
      @Nullable String model,
      @Nullable String effort,
      @Nullable String nativeAgent,
      List<String> launchArgs)
      implements AgentConfig {

    public Local {
      launchArgs = launchArgs == null ? List.of() : List.copyOf(launchArgs);
    }

    @Override
    public String driver() {
      return "local";
    }
  }
}
