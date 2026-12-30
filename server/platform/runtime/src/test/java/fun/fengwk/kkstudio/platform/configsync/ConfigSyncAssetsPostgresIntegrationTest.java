package fun.fengwk.kkstudio.platform.configsync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncExportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportCheckRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncImportRequestDTO;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.StorageIntegrationSupport;

import java.util.List;

class ConfigSyncAssetsPostgresIntegrationTest extends PostgresSpringTestSupport {
  @Autowired private ConfigSyncService sync;
  @Autowired private SkillPackageService packages;
  @Autowired private McpServerService servers;
  @Autowired private JdbcTemplate jdbc;
  @MockitoBean private StorageMaintenance maintenance;
  @MockitoBean private SkillSource source;

  @Test
  void localAgentRequiresOwnedEnvironmentAndConflictsCannotExpandPermissions() {
    var owner = StorageIntegrationSupport.createOwner(jdbc);
    var borrower = StorageIntegrationSupport.createOwner(jdbc);
    var request = new ConfigSyncImportRequestDTO();
    String agent =
        """
        format: kk-studio-user-config-v1
        agents:
          - name: helper
            driver: local
            environmentName: dev
            runtime: claude
            cliPermissions: []
        """;
    request.setYaml(agent + "environments:\n  - {name: dev, daemonConfig: {}}\n");
    assertThat(sync.importYaml(owner, request).getImported()).hasSize(2);
    jdbc.update(
        "insert into environment_share(environment_id,user_id) select id,? from environment where owner_user_id=? and name='dev'",
        borrower,
        owner);
    request.setYaml(agent.replace("[]", "[SHARE]"));
    request.setAllowPartial(true);
    var result = sync.importYaml(borrower, request);
    assertThat(result.getImported()).isEmpty();
    assertThat(result.getSkipped()).hasSize(1);
    request.setKeepExisting(true);
    request.setConfirmedConflicts(List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "dev/helper")));
    assertThat(sync.importYaml(owner, request).getImported()).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "select cardinality(cli_permissions) from agent where owner_user_id=? and name='helper'",
                Integer.class,
                owner))
        .isZero();
  }

  @Test
  void portableClosureRestoresOnlyOwnerAssetsInSelectionOrderAndRollsBackTogether() {
    var owner = StorageIntegrationSupport.createOwner(jdbc);
    var destination = StorageIntegrationSupport.createOwner(jdbc);
    var check = new ConfigSyncImportCheckRequestDTO();
    String commit = "a".repeat(40);
    String file =
        """
        format: kk-studio-user-config-v1
        mcpServers:
          - {name: first, config: {type: stdio, command: tool}}
          - {name: last, config: {type: stdio, command: other}}
        skillPackages:
          - {name: alpha, repository: https://git.example.com/a, branch: main, commitId: '%s', includePatterns: ['fi*']}
          - {name: beta, repository: https://git.example.com/b, branch: main, commitId: '%s'}
        environments:
          - name: dev
            daemonConfig: {}
            mcpServerNames: [last, first]
            skillPackageNames: [beta, alpha]
        """
            .formatted(commit, commit);
    check.setYaml(file);
    var preview = sync.checkImport(owner, check);
    assertThat(preview.getCreated()).hasSize(5);
    verifyNoInteractions(source);
    for (String repo : List.of("https://git.example.com/a", "https://git.example.com/b")) {
      var skill =
          new SkillSource.Candidate(
              ".",
              "find",
              "about",
              List.of(new SkillSource.SourceFile("SKILL.md", false, new byte[] {1})));
      when(source.read(repo, "main", null))
          .thenReturn(new SkillSource.Snapshot(repo, "main", commit, List.of(skill)));
    }
    var request = new ConfigSyncImportRequestDTO();
    request.setYaml(file);
    assertThat(sync.importYaml(owner, request).getImported()).isEqualTo(preview.getCreated());
    var export = new ConfigSyncExportRequestDTO();
    export.setItems(List.of(new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "dev")));
    jdbc.update(
        "update skill_package set access_token='synthetic-only',env='{\"PRIVATE_KEY\":\"synthetic-only\"}' where owner_user_id=?",
        owner);
    jdbc.update(
        "update environment set config=config || '{\"variables\":{\"PRIVATE_KEY\":\"synthetic-only\"}}'::jsonb where owner_user_id=?",
        owner);
    jdbc.update(
        "update mcp_server set config=config || '{\"env\":{\"PRIVATE_KEY\":\"synthetic-only\"}}'::jsonb where owner_user_id=?",
        owner);
    String yaml = sync.export(owner, export).getYaml();
    assertThat(yaml).doesNotContain("synthetic-only", "PRIVATE_KEY", "accessToken");
    request.setYaml(yaml);
    var imported = sync.importYaml(destination, request);
    assertThat(imported.getImported()).hasSize(5);
    assertThat(imported.getCredentialsRequired()).containsExactlyElementsOf(imported.getImported());
    check.setYaml(file.replace("name: dev", "name: another"));
    var reuse = sync.checkImport(destination, check);
    assertThat(reuse.getConflicts()).hasSize(4);
    assertThat(reuse.getCreated())
        .containsExactly(new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "another"));
    var restored =
        ConfigSyncFixtures.parser(new ConfigSyncYaml())
            .parse(sync.export(destination, export).getYaml());
    var env = restored.environments().getFirst();
    assertThat(env.mcpServerNames()).containsExactly("last", "first");
    assertThat(env.skillPackageNames()).containsExactly("beta", "alpha");
    assertThat(restored.skillPackages())
        .anyMatch(
            pkg ->
                pkg.name().equals("alpha")
                    && pkg.includePatterns().equals(List.of("fi*"))
                    && pkg.commitId().equals(commit));
    var third = StorageIntegrationSupport.createOwner(jdbc);
    String repo = "https://git.example.com/b";
    var snapshot = source.read(repo, "main", null);
    when(source.read(repo, "main", null))
        .thenAnswer(
            invocation -> {
              servers.create(third, restored.mcpServers().getLast());
              return snapshot;
            });
    assertThatThrownBy(() -> sync.importYaml(third, request)).isInstanceOf(DomainException.class);
    assertThat(servers.list(third)).hasSize(1);
    assertThat(packages.list(third)).isEmpty();
  }
}
