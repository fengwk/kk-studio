package fun.fengwk.kkstudio.platform.harness.http;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelVariantDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionResourceInputs;

import java.util.List;

/** Advisory composer options for the effective placement, not a grant to start a turn. */
@Service
public class HarnessThreadSettingsQuery {
  private static final int OPTIONS_LIMIT = 100;
  private final HarnessThreadService threads;
  private final SpaceAccess access;
  private final SpaceRelations relations;
  private final ModelService models;
  private final JdbcClient jdbc;

  public HarnessThreadSettingsQuery(
      HarnessThreadService threads,
      SpaceAccess access,
      SpaceRelations relations,
      ModelService models,
      JdbcClient jdbc) {
    this.threads = threads;
    this.access = access;
    this.relations = relations;
    this.models = models;
    this.jdbc = jdbc;
  }

  public record AgentOption(
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long id,
      String name,
      String driver,
      boolean modelOverrideAllowed) {}

  public record ModelOption(
      String id,
      String name,
      String type,
      @Nullable String defaultVariant,
      List<String> variants,
      boolean truncated) {
    private static ModelOption of(ModelDTO model) {
      var config = model.getConfig();
      List<ModelVariantDTO> variants = config.getVariants();
      return new ModelOption(
          model.getId().toString(),
          model.getName(),
          model instanceof ModelGroupDTO ? "GROUP" : "MODEL",
          config.getDefaultVariant(),
          variants.stream().limit(OPTIONS_LIMIT).map(ModelVariantDTO::getId).toList(),
          variants.size() > OPTIONS_LIMIT);
    }
  }

  public record Settings(
      String threadId,
      String headEntryId,
      long version,
      ThreadRuntimeStatus status,
      boolean yoloEnabled,
      HarnessBranchSettingsDTO branchSettings,
      @Nullable String selectionUnavailableReason,
      List<AgentOption> agents,
      List<ModelOption> builtinModels,
      @Nullable String localModelCatalogUnavailableReason,
      boolean truncated) {}

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Settings get(Target target) {
    var placement = target.requireCurrent();
    var current = threads.getSettings(target.threadId());
    var thread = current.status().thread();
    var status = current.status().runtimeStatus();
    String unavailable = selectionUnavailable(target, placement.environmentId(), status);
    var agents =
        unavailable == null ? agents(target, placement.environmentId()) : List.<AgentOption>of();
    var offered = agents.stream().limit(OPTIONS_LIMIT).toList();
    var builtin =
        offersOverrides(offered, "builtin")
            ? models.listModels(target.actor(), OPTIONS_LIMIT + 1)
            : List.<ModelDTO>of();
    var modelOptions = builtin.stream().limit(OPTIONS_LIMIT).map(ModelOption::of).toList();
    return new Settings(
        thread.id().toString(),
        thread.headEntryId().toString(),
        thread.version(),
        status,
        thread.yoloEnabled(),
        current.branch(),
        unavailable,
        offered,
        modelOptions,
        offersOverrides(offered, "local") ? "LOCAL_MODEL_CATALOG_REQUIRES_WEB" : null,
        agents.size() > OPTIONS_LIMIT
            || builtin.size() > OPTIONS_LIMIT
            || modelOptions.stream().anyMatch(ModelOption::truncated));
  }

  private @Nullable String selectionUnavailable(
      Target target, Long environmentId, ThreadRuntimeStatus status) {
    if (!relations.isActive(target.space())) {
      return "SPACE_ARCHIVED";
    }
    if (status != ThreadRuntimeStatus.IDLE) {
      return "THREAD_BUSY";
    }
    return access.canUseEnv(target.actor(), environmentId, target.space())
        ? null
        : "ENVIRONMENT_UNAVAILABLE";
  }

  private static boolean offersOverrides(List<AgentOption> agents, String driver) {
    return agents.stream()
        .anyMatch(agent -> agent.modelOverrideAllowed() && driver.equals(agent.driver()));
  }

  private List<AgentOption> agents(Target target, Long environmentId) {
    return jdbc.sql(
            """
        with agent_shares as (
          select id, owner_user_id as owner_id from agent where id = any(:shared)
        )
        select id, name, driver, owner_id = :actor as model_override_allowed from (
        """
                + ExecutionResourceInputs.AGENTS
                + """
        ) a where driver = 'builtin' or (driver = 'local' and environment_id = :environment)
        order by name, id limit :limit
        """)
        .param("actor", target.actor())
        .param(
            "shared",
            new SqlArrayValue("bigint", relations.sharedAgentIdsInSpace(target.space()).toArray()))
        .param("environment", environmentId)
        .param("limit", OPTIONS_LIMIT + 1)
        .query(AgentOption.class)
        .list();
  }
}
