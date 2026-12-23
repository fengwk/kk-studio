package fun.fengwk.kkstudio.harness.builtin.model;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.port.store.StreamCheckpoint;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** ModelInvocation 共享的测试 fixture。 */
final class InvocationTestData {

  static final EnvironmentId ENV_ID = EnvironmentId.parse("11111111-1111-1111-1111-111111111111");

  private InvocationTestData() {}

  static ToolDescriptor toolDescriptor(String name) {
    return new ToolDescriptor(
        name,
        "description of " + name,
        name,
        new InputSchema("arguments", Map.of(), Set.of(), false),
        ToolSideEffect.READ_ONLY,
        Duration.ofSeconds(30));
  }

  static ToolBinding host(String name) {
    return new ToolBinding(
        definition(name),
        new ContributorBinding("core", name),
        EnvironmentSupport.NONE,
        null,
        null,
        null);
  }

  static ToolBinding environment(String name) {
    return environment(name, ENV_ID);
  }

  static ToolBinding environment(String name, EnvironmentId environment) {
    return new ToolBinding(
        definition(name),
        new ContributorBinding("base", name),
        EnvironmentSupport.REQUIRED,
        environment,
        "dev",
        (environment) == null ? null : "/workspace");
  }

  private static AgentToolDefinition definition(String name) {
    return new AgentToolDefinition(toolDescriptor(name), ToolVisibility.SELECTABLE);
  }

  static ModelDescriptor modelDescriptor() {
    return new ModelDescriptor(
        "provider", "model", "model", Set.of(ModelInputModality.TEXT), true, true, false, false);
  }

  static ProviderRequest providerRequest(List<ToolBinding> bindings) {
    return new ProviderRequest(
        modelDescriptor(),
        new ModelVariant("v1", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        List.of(),
        bindings.stream()
            .map(
                binding ->
                    new ProviderToolDefinition(
                        binding.descriptor().name(), binding.descriptor().description(), "{}"))
            .toList(),
        ProviderCacheControl.none());
  }

  static ProviderResponse response() {
    return new ProviderResponse(
        "hello",
        null,
        List.of(),
        GenerationStopReason.COMPLETE,
        new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
        "req-1",
        null,
        null);
  }

  static ModelInvocationError error() {
    return new ModelInvocationError(ProviderErrorKind.TRANSIENT, "model boom");
  }

  static StreamCheckpoint checkpoint(int attempt) {
    return new StreamCheckpoint(attempt, 0L, "partial", "");
  }

  static ModelRequestSpec requestSpec(List<ToolBinding> bindings) {
    ProviderRequest provider = providerRequest(bindings);
    return spec(
        ProviderType.OPENAI,
        provider.model(),
        provider.variant(),
        1024,
        "Test system instruction.",
        bindings,
        List.of());
  }

  static ModelRequestSpec requestSpec() {
    return requestSpec(List.of(host("bash")));
  }
}
