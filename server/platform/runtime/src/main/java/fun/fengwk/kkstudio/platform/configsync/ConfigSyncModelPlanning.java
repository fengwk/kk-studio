package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncRefs.modelKey;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncRefs.providerKey;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.SingleModelCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelDefaultVariantResolver;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.ModelSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Model 可用池的判定：快照 Model 先进入池，调用方已剔除同名冲突的新增条目在此判定 Provider 依赖，最后消解组依赖并按 MODEL → GROUP 排序。
 *
 * <p>只做确定性判定，不写数据库；组只能引用池中的 MODEL，任一成员缺失或 Variant 未声明时移除该组，依赖它的 Agent 随池判定被 skip。
 */
final class ConfigSyncModelPlanning {

  private final ModelRuntimeConfigParser configParser;
  private final ModelGroupConfigCodec groupConfigCodec;

  ConfigSyncModelPlanning(
      ModelRuntimeConfigParser configParser, ModelGroupConfigCodec groupConfigCodec) {
    this.configParser = configParser;
    this.groupConfigCodec = groupConfigCodec;
  }

  ModelPlan plan(
      ConfigSyncParser.ParsedDocument document,
      ConfigSyncSnapshot snapshot,
      List<ConfigSyncSkipped> skipped,
      List<ConfigSyncRef> imported) {
    Map<String, ProviderIdentity> availableProviders =
        planProviders(document, snapshot, skipped, imported);
    Set<String> skippedModels = ConfigSyncSkippedNames.keys(skipped, ConfigSyncKind.MODELS);
    Map<String, ModelAvailability> availableModels = new LinkedHashMap<>();
    Map<String, Model> existingModels = new LinkedHashMap<>();
    for (Model model : snapshot.models()) {
      if (existingModels.putIfAbsent(modelKey(model.name()), model) != null) {
        throw DomainException.validation("config_sync", "ambiguous existing model name");
      }
    }
    for (var entry : existingModels.entrySet()) {
      Model model = entry.getValue();
      String key = entry.getKey();
      if (skippedModels.contains(key)) {
        continue;
      }
      if (model.kind() == ModelKind.MODEL) {
        if (!availableProviders.containsKey(providerKey(model.providerName()))) {
          continue;
        }
        // 快照中的 Model 以 DB config 为准；解码失败与写入路径一致地硬拒绝。
        availableModels.put(
            key,
            new ModelAvailability(
                model.name(), ModelKind.MODEL, configParser.decode(model.configJson()), null));
      } else {
        availableModels.put(
            key,
            new ModelAvailability(
                model.name(),
                ModelKind.GROUP,
                null,
                groupConfigCodec.decode(
                    model.groupConfigJson(),
                    ModelGroupConfigCodec.toMemberDtos(model.groupMembers()))));
      }
    }
    List<ModelSpec> candidateModels = new ArrayList<>();
    for (ModelSpec spec : document.models()) {
      String key = modelKey(spec.name());
      ModelKind kind = spec.kind();
      if (kind == ModelKind.MODEL) {
        ProviderIdentity providerIdentity =
            availableProviders.get(providerKey(spec.providerName()));
        if (providerIdentity == null) {
          skipped.add(
              new ConfigSyncSkipped(
                  ConfigSyncKind.MODELS, spec.name(), "missing provider: " + spec.providerName()));
          continue;
        }
        SingleModelCreateDTO model = (SingleModelCreateDTO) spec.properties();
        ModelService.validateVariantCapabilities(
            spec.providerName(),
            providerIdentity.providerType(),
            providerIdentity.endpoint(),
            model.getModelId(),
            spec.config());
        spec = withProviderName(spec, model, providerIdentity.name());
      }
      availableModels.put(
          key, new ModelAvailability(spec.name(), kind, spec.config(), spec.group()));
      candidateModels.add(spec);
    }
    removeUnsatisfiedGroups(availableModels, skipped);
    List<ModelSpec> ordered = orderModels(candidateModels, availableModels, imported);
    return new ModelPlan(availableModels, ordered);
  }

  private static Map<String, ProviderIdentity> planProviders(
      ConfigSyncParser.ParsedDocument document,
      ConfigSyncSnapshot snapshot,
      List<ConfigSyncSkipped> skipped,
      List<ConfigSyncRef> imported) {
    Map<String, ProviderIdentity> providers = new LinkedHashMap<>();
    for (Provider provider : snapshot.providers()) {
      if (providers.putIfAbsent(
              providerKey(provider.name()),
              new ProviderIdentity(provider.name(), provider.providerType(), provider.baseUrl()))
          != null) {
        throw DomainException.validation("config_sync", "ambiguous existing provider name");
      }
    }
    providers.keySet().removeAll(ConfigSyncSkippedNames.keys(skipped, ConfigSyncKind.PROVIDERS));
    for (var spec : document.providers()) {
      providers.put(
          providerKey(spec.name()),
          new ProviderIdentity(spec.name(), spec.providerType(), spec.properties().getBaseUrl()));
      imported.add(ConfigSyncRefs.ref(ConfigSyncKind.PROVIDERS, spec.name()));
    }
    return providers;
  }

  /** 组只能引用可用的 MODEL；任一成员缺失或 Variant 未声明时移除该组，依赖它的 Agent 随池判定被 skip。 */
  private static void removeUnsatisfiedGroups(
      Map<String, ModelAvailability> availableModels, List<ConfigSyncSkipped> skipped) {
    Iterator<ModelAvailability> models = availableModels.values().iterator();
    while (models.hasNext()) {
      ModelAvailability model = models.next();
      String reason = groupUnsatisfiedReason(model, availableModels);
      if (reason != null) {
        skipped.add(new ConfigSyncSkipped(ConfigSyncKind.MODELS, model.name(), reason));
        models.remove();
      }
    }
  }

  /** 写入顺序先 MODEL 后 GROUP：同一次导入中的组必须能看到已插入的成员行。 */
  private static List<ModelSpec> orderModels(
      List<ModelSpec> candidateModels,
      Map<String, ModelAvailability> availableModels,
      List<ConfigSyncRef> imported) {
    List<ModelSpec> models = new ArrayList<>();
    for (ModelKind kind : List.of(ModelKind.MODEL, ModelKind.GROUP)) {
      for (ModelSpec spec : candidateModels) {
        if (!availableModels.containsKey(modelKey(spec.name())) || spec.kind() != kind) {
          continue;
        }
        models.add(kind == ModelKind.GROUP ? resolveGroupMembers(spec, availableModels) : spec);
        imported.add(ConfigSyncRefs.model(spec.name()));
      }
    }
    return models;
  }

  /** 非组的可用性恒为满足；组要求每个成员都是当前池中的 MODEL 且 Variant 已声明。 */
  private static String groupUnsatisfiedReason(
      ModelAvailability model, Map<String, ModelAvailability> availableModels) {
    if (model.kind() == ModelKind.MODEL) {
      return null;
    }
    for (var member : model.group().getMembers()) {
      ModelAvailability target = availableModels.get(modelKey(member.getModelName()));
      if (target == null) {
        return "missing group member: " + member.getModelName();
      }
      if (target.kind() != ModelKind.MODEL) {
        return "group member is not a model: " + member.getModelName();
      }
      if (member.getVariant() != null && !member.getVariant().isBlank()) {
        try {
          ModelDefaultVariantResolver.resolveConfiguredVariant(
              member.getModelName(), member.getVariant(), target.config());
        } catch (IllegalArgumentException error) {
          return "group member references unknown variant: " + member.getModelName();
        }
      }
    }
    return null;
  }

  // 写入计划使用匹配到的实际名称，复用目录写入服务与其现有的锁定规则。
  private static ModelSpec withProviderName(
      ModelSpec spec, SingleModelCreateDTO source, String providerName) {
    SingleModelCreateDTO target = new SingleModelCreateDTO();
    target.setName(source.getName());
    target.setDescription(source.getDescription());
    target.setProviderName(providerName);
    target.setModelId(source.getModelId());
    target.setConfig(source.getConfig());
    return new ModelSpec(spec.name(), spec.kind(), target);
  }

  private static ModelSpec resolveGroupMembers(
      ModelSpec spec, Map<String, ModelAvailability> availableModels) {
    ModelGroupConfigDTO group = new ModelGroupConfigDTO();
    group.setCooldownSeconds(spec.group().getCooldownSeconds());
    group.setFallbackStatusCodes(spec.group().getFallbackStatusCodes());
    group.setMembers(
        spec.group().getMembers().stream()
            .map(
                member -> {
                  ModelGroupMemberDTO resolved = new ModelGroupMemberDTO();
                  resolved.setModelName(
                      availableModels.get(modelKey(member.getModelName())).name());
                  resolved.setVariant(member.getVariant());
                  return resolved;
                })
            .toList());
    ModelGroupCreateDTO source = (ModelGroupCreateDTO) spec.properties();
    ModelGroupCreateDTO target = new ModelGroupCreateDTO();
    target.setName(source.getName());
    target.setDescription(source.getDescription());
    target.setGroup(group);
    return new ModelSpec(spec.name(), spec.kind(), target);
  }

  /** 池中一个 Model 的形态；{@code group} 仅对 GROUP 有值，{@code config} 仅对 MODEL 有值。 */
  record ModelAvailability(
      String name, ModelKind kind, ModelConfigDTO config, ModelGroupConfigDTO group) {}

  record ModelPlan(Map<String, ModelAvailability> available, List<ModelSpec> ordered) {}

  private record ProviderIdentity(String name, ProviderType providerType, String endpoint) {}
}
