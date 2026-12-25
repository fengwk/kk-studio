package fun.fengwk.kkstudio.harness.codec;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.codec.AgentToolDefinitionJsonCodec;

import java.util.Objects;

/** 一个 durable Tool binding 的严格、确定性 JSON codec。 */
public final class ToolBindingJsonCodec {

  private static final String CONTEXT = "toolBinding";
  private static final AgentToolDefinitionJsonCodec DEFINITION_CODEC =
      new AgentToolDefinitionJsonCodec();

  public String encode(ToolBinding binding) {
    return InvocationJsonSupport.write(encodeNode(binding), CONTEXT);
  }

  public ObjectNode encodeNode(ToolBinding binding) {
    Objects.requireNonNull(binding, "binding");
    ObjectNode node = InvocationJsonSupport.NODES.objectNode();
    node.set("definition", DEFINITION_CODEC.encodeNode(binding.definition()));
    node.set("contributor", encodeContributor(binding.contributor()));
    node.put("environmentSupport", binding.environmentSupport().name());
    node.put(
        "environmentId",
        binding.environmentId() == null ? null : binding.environmentId().toString());
    node.put("environmentName", binding.environmentName());
    node.put("workdir", binding.workdir());
    return node;
  }

  public ToolBinding decode(String json) {
    return decodeNode(InvocationJsonSupport.parse(json, CONTEXT));
  }

  public ToolBinding decodeNode(JsonNode value) {
    ObjectNode node = InvocationJsonSupport.object(value, CONTEXT);
    InvocationJsonSupport.requireFields(
        node,
        CONTEXT,
        "definition",
        "contributor",
        "environmentSupport",
        "environmentId",
        "environmentName",
        "workdir");
    AgentToolDefinition definition =
        DEFINITION_CODEC.decodeNode(InvocationJsonSupport.required(node, "definition", CONTEXT));
    ContributorBinding contributor =
        decodeContributor(InvocationJsonSupport.required(node, "contributor", CONTEXT));
    EnvironmentSupport environmentSupport =
        InvocationJsonSupport.requiredEnum(
            node, "environmentSupport", EnvironmentSupport.class, CONTEXT);
    EnvironmentId environmentId =
        InvocationJsonSupport.nullableEnvironmentId(node, "environmentId", CONTEXT);
    String environmentName = InvocationJsonSupport.nullableText(node, "environmentName", CONTEXT);
    return new ToolBinding(
        definition,
        contributor,
        environmentSupport,
        environmentId,
        environmentName,
        InvocationJsonSupport.nullableText(node, "workdir", CONTEXT));
  }

  private static ObjectNode encodeContributor(ContributorBinding contributor) {
    ObjectNode node = InvocationJsonSupport.NODES.objectNode();
    node.put("contributorId", contributor.contributorId());
    node.put("localName", contributor.localName());
    return node;
  }

  private static ContributorBinding decodeContributor(JsonNode value) {
    String context = CONTEXT + ".contributor";
    ObjectNode node = InvocationJsonSupport.object(value, context);
    InvocationJsonSupport.requireFields(node, context, "contributorId", "localName");
    return new ContributorBinding(
        JsonCodecSupport.requiredText(node, "contributorId", context),
        JsonCodecSupport.requiredText(node, "localName", context));
  }
}
