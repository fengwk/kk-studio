package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadSettingsQuery;

import java.util.LinkedHashMap;

@Configuration(proxyBeanMethods = false)
class ExecutionThreadSelectionOperations {
  private final ObjectProvider<HarnessThreadService> threads;
  private final ObjectProvider<HarnessThreadSettingsQuery> settings;
  private final HarnessThreadExecutionAccess access;
  private final ObjectMapper json;

  ExecutionThreadSelectionOperations(
      ObjectProvider<HarnessThreadService> threads,
      ObjectProvider<HarnessThreadSettingsQuery> settings,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    this.threads = threads;
    this.settings = settings;
    this.access = access;
    this.json = json;
  }

  @Bean
  ExecutionThreadOperation threadAgents() {
    return operation("thread.agents");
  }

  @Bean
  ExecutionThreadOperation threadAgent() {
    return operation("thread.agent");
  }

  @Bean
  ExecutionThreadOperation threadModels() {
    return operation("thread.models");
  }

  @Bean
  ExecutionThreadOperation threadModel() {
    return operation("thread.model");
  }

  private ExecutionThreadOperation operation(String name) {
    return new ExecutionThreadOperation(name, threads, access, json) {
      @Override
      Object invoke(Target target, Arguments args) {
        var current = settings.getObject().get(target);
        var branch = current.branchSettings();
        var result = new LinkedHashMap<String, Object>();
        result.put("threadId", current.threadId());
        switch (name) {
          case "thread.agent" -> {
            result.put("agentId", branch.getAgentId());
            result.put("agentName", branch.getAgentName());
            result.put("driver", branch.getDriver());
          }
          case "thread.model" -> {
            result.put("modelName", branch.getModelName());
            result.put("variant", branch.getVariant());
            result.put("execution", branch.getExecution());
          }
          case "thread.agents", "thread.models" -> {
            boolean agents = name.equals("thread.agents");
            result.put("items", agents ? current.agents() : current.builtinModels());
            if (!agents) {
              result.put(
                  "localModelCatalogUnavailableReason",
                  current.localModelCatalogUnavailableReason());
            }
            result.put("selectionUnavailableReason", current.selectionUnavailableReason());
            result.put("truncated", current.truncated());
          }
          default -> throw new IllegalStateException(name);
        }
        return result;
      }
    };
  }
}
