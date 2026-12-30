package fun.fengwk.kkstudio.web.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentDefinitionDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Import(EnvironmentSkillRefreshPostgresIntegrationTest.Storage.class)
class EnvironmentSkillRefreshPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String COMMIT = "1".repeat(40);
  @Autowired private StudioAccountService accounts;
  @Autowired private SkillPackageService packages;
  @Autowired private EnvironmentService environments;
  @Autowired private EnvironmentRepository repository;
  @Autowired private SkillPlanSource plans;
  @MockitoBean private SkillSource source;
  @MockitoBean private SkillRelay relay;
  @MockitoBean private EnvironmentHostRoutes routes;
  @MockitoSpyBean private EnvironmentChangeNotifier notifier;

  @Test
  void orderedWholePackagesAndAtomicRefreshWithoutAgents() {
    Long owner = accounts.create("refresh-alice", "password-123", StudioRole.USER).id();
    when(source.read(any(), any(), any()))
        .thenAnswer(
            invocation ->
                new SkillSource.Snapshot(
                    invocation.getArgument(0),
                    "main",
                    COMMIT,
                    List.of(candidate("alpha"), candidate("beta"))));
    var first = save(owner, "first", null, "one");
    var second = save(owner, "second", null, "two");
    var selected =
        create(owner, "selected", List.of(second.id().toString(), first.id().toString()));
    var offline = create(owner, "offline", List.of(first.id().toString()));
    var other = create(owner, "other", List.of(second.id().toString()));
    var plan = plans.allowed(selected);
    assertThat(plan).extracting(SkillPlanSource.Asset::id).containsExactly(second.id(), first.id());
    assertThat(plan).extracting(SkillPlanSource.Asset::name).containsExactly("second", "first");
    assertThat(repository.runtimeConfig(repository.getById(selected)).getSkillVariables())
        .containsEntry("TOOLS_KEY", "one");
    long version = repository.getById(selected).getVersion();
    long offlineVersion = repository.getById(offline).getVersion();
    long otherVersion = repository.getById(other).getVersion();
    var stamp = new HostStamp(EnvironmentId.of(selected), UUID.randomUUID());
    when(routes.ready(stamp.environmentId())).thenReturn(Optional.of(stamp));
    var updated = save(owner, "first", first, "three");
    verify(relay, timeout(5000)).sync(stamp);
    assertThat(repository.getById(selected).getVersion()).isEqualTo(version + 1);
    assertThat(repository.getById(offline).getVersion()).isEqualTo(offlineVersion + 1);
    assertThat(repository.getById(other).getVersion()).isEqualTo(otherVersion);
    assertThat(repository.runtimeConfig(repository.getById(selected)).getSkillVariables())
        .containsEntry("TOOLS_KEY", "three");
    doThrow(new IllegalStateException("notification failed"))
        .when(notifier)
        .environmentChanged(offline);
    assertThatThrownBy(() -> save(owner, "first", updated, "four"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("notification failed");
    assertThat(repository.getById(selected).getVersion()).isEqualTo(version + 1);
    assertThat(packages.get(owner, first.id()).version()).isEqualTo(updated.version());
    assertThat(repository.runtimeConfig(repository.getById(selected)).getSkillVariables())
        .containsEntry("TOOLS_KEY", "three");

    var clear = new EnvironmentUpdateDTO();
    clear.setExpectedVersion(version + 1);
    clear.setDaemonConfig(new EnvironmentDefinitionDTO());
    environments.update(owner, stamp.environmentId(), clear);
    verify(relay, timeout(5000).times(2)).sync(stamp);
    assertThat(plans.allowed(selected)).isEmpty();
    assertThat(repository.runtimeConfig(repository.getById(selected)).getSkillVariables())
        .isEmpty();
  }

  private Long create(Long owner, String name, List<String> ids) {
    var request = new EnvironmentCreateDTO();
    request.setName(name);
    request.setDaemonConfig(new EnvironmentDefinitionDTO());
    request.setSkillPackageIds(ids);
    return Long.valueOf(environments.create(owner, request).getId());
  }

  private SkillPackageDTO save(Long owner, String name, SkillPackageDTO previous, String value) {
    return packages.save(
        owner,
        new SkillPackageSaveRequestDTO(
            previous == null ? null : previous.id(),
            previous == null ? "https://git.example.com/team/" + name + ".git" : null,
            null,
            null,
            null,
            name,
            "about",
            COMMIT,
            previous == null ? null : previous.version(),
            Map.of("TOOLS_KEY", new SecretUpdate(SecretUpdate.Operation.SET, value))));
  }

  private static SkillSource.Candidate candidate(String name) {
    return new SkillSource.Candidate(
        name,
        name,
        "about",
        List.of(new SkillSource.SourceFile("SKILL.md", false, new byte[] {1})));
  }

  static class Storage implements BeanPostProcessor {
    private final InMemoryS3StorageService storage = new InMemoryS3StorageService();

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
      return bean instanceof S3StorageService ? storage : bean;
    }
  }
}
