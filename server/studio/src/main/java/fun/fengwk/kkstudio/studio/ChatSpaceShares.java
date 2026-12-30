package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentSharedProjection;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.orchestration.SpaceDirectoryInputs;

import java.util.List;

/** Actor-scoped inputs for the workbench, read within the caller's membership snapshot. */
@Service
public class ChatSpaceShares {
  record Cli(boolean available, List<String> limit) {}

  private final SpaceDirectoryInputs inputs;
  private final AgentShareService agents;
  private final EnvironmentShareService environments;
  private final AgentRepository catalog;

  public ChatSpaceShares(
      SpaceDirectoryInputs inputs,
      AgentShareService agents,
      EnvironmentShareService environments,
      AgentRepository catalog) {
    this.inputs = inputs;
    this.agents = agents;
    this.environments = environments;
    this.catalog = catalog;
  }

  List<SpaceDirectoryInputs.Environment> environments(Long actor) {
    return inputs.environments(actor, environments.borrowedIds(actor));
  }

  List<AgentSharedProjection.Key> agents(Long actor) {
    return inputs.agentCandidates(actor, agents.borrowedIds(actor));
  }

  Cli cli(AgentSharedProjection.Key key) {
    var agent = catalog.getById(key.ownerId(), key.id());
    boolean shell =
        agent.config() instanceof AgentConfig.Builtin builtin
            && builtin.tools().contains(BuiltinTools.SHELL);
    return new Cli(shell, agent.cliPermissions());
  }

  boolean canReadWithCli(Long actor, AgentSharedProjection.Key key) {
    var cli = cli(key);
    return cli.available()
        && cli.limit().contains("READ")
        && (actor.equals(key.ownerId())
            || agents.effectiveCliPermissions(actor, key.id()).contains("READ"));
  }
}
