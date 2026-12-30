package fun.fengwk.kkstudio.platform.orchestration.personal;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.account.CliConfirmations.Action;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.orchestration.personal.PersonalCommand.Input;

import java.util.Map;
import java.util.Set;

@Service
final class PersonalApprovalService {
  private final TransactionTemplate tx;
  private final TransactionTemplate authorization;
  private final JdbcClient jdbc;
  private final StudioUserLock users;
  private final CliConfirmations approvals;
  private final AgentService agents;
  private final EnvironmentService environments;
  private final EnvironmentShareService shares;
  private final ProviderService providers;
  private final ModelService models;
  private final McpServerService mcp;
  private final SkillPackageService packages;

  PersonalApprovalService(
      PlatformTransactionManager transactions,
      JdbcClient jdbc,
      StudioUserLock users,
      CliConfirmations approvals,
      AgentService agents,
      EnvironmentService environments,
      EnvironmentShareService shares,
      ProviderService providers,
      ModelService models,
      McpServerService mcp,
      SkillPackageService packages) {
    tx = new TransactionTemplate(transactions);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    // Harness execution lookup requires a fresh snapshot, not the mutation transaction.
    authorization = new TransactionTemplate(transactions);
    authorization.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    authorization.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    authorization.setReadOnly(true);
    this.jdbc = jdbc;
    this.users = users;
    this.approvals = approvals;
    this.agents = agents;
    this.environments = environments;
    this.shares = shares;
    this.providers = providers;
    this.models = models;
    this.mcp = mcp;
    this.packages = packages;
  }

  Object execute(Input i) {
    return tx.execute(
        status -> {
          Long owner = i.owner();
          Long id = i.id();
          boolean share = i.operation().equals("user.environment.share");
          if (share) {
            if (owner.equals(i.user())) {
              throw DomainException.validation("userId", "Cannot share with the owner");
            }
            if (users.availability(Set.of(owner, i.user()), true).disabled()) {
              throw DomainException.forbidden("ACCOUNT_UNAVAILABLE", "Enabled accounts required");
            }
          }
          Target target = target(i);
          if (share) {
            if (shares.lockGrant(i.user(), id)) {
              throw DomainException.conflict("ALREADY_SHARED", "Already shared with this user");
            }
          } else if (target.version() != i.version()) {
            throw DomainException.versionConflict("resource", i.version(), target.version());
          }
          Action action =
              new Action(
                  owner,
                  i.executionId(),
                  i.operation(),
                  id,
                  target.name(),
                  target.version(),
                  i.user(),
                  null);
          if (!Boolean.TRUE.equals(
              authorization.execute(ignored -> i.authorized().getAsBoolean()))) {
            throw DomainException.forbidden("ACCESS_REVOKED", "Execution no longer authorized");
          }
          if (i.confirmation() == null) {
            return approvals.request(action);
          }
          approvals.consume(action, i.confirmation());
          switch (i.operation()) {
            case "user.environment.share" -> shares.share(owner, id, i.user());
            case "user.environment.delete" -> environments.delete(
                owner, EnvironmentId.of(id), i.version());
            case "user.agent.delete" -> agents.deleteAgent(owner, id, i.version());
            case "user.provider.delete" -> providers.deleteProvider(
                owner, target.name(), i.version());
            case "user.model.delete", "user.model-group.delete" -> models.deleteModel(
                owner, target.name(), i.version());
            case "user.mcp.delete" -> mcp.delete(owner, id, i.version());
            case "user.skill-package.delete" -> packages.delete(owner, id, i.version());
            default -> throw new IllegalArgumentException();
          }
          return Map.of(share ? "shared" : "deleted", true);
        });
  }

  private record Target(String name, long version) {}

  private Target target(Input i) {
    // Package deletion takes an owner advisory lock before its row lock and rechecks ID/version.
    if (i.operation().equals("user.skill-package.delete")) {
      var current = packages.get(i.owner(), i.id());
      return new Target(current.name(), current.version());
    }
    // Keep ID and name inseparable until the name-based provider/model CAS has finished.
    String sql =
        switch (i.operation()) {
          case "user.agent.delete" -> "select name, version from agent where owner_user_id=? and id=? and deleted_at is null for update";
          case "user.environment.delete",
              "user.environment.share" -> "select name, version from environment where owner_user_id=? and id=? and deleted_at is null for update";
          case "user.provider.delete" -> "select name, version from provider where owner_user_id=? and id=? for update";
          case "user.model.delete" -> "select name, version from model where owner_user_id=? and id=? and kind='MODEL' for update";
          case "user.model-group.delete" -> "select name, version from model where owner_user_id=? and id=? and kind='GROUP' for update";
          case "user.mcp.delete" -> "select name, version from mcp_server where owner_user_id=? and id=? for update";
          default -> throw new IllegalArgumentException();
        };
    return jdbc.sql(sql)
        .params(i.owner(), i.id())
        .query((rs, n) -> new Target(rs.getString(1), rs.getLong(2)))
        .optional()
        .orElseThrow(() -> DomainException.notFound("resource"));
  }
}
