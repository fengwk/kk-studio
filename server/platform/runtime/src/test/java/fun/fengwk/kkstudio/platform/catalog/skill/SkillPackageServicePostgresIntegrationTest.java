package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.SourceFile;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackagePreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPackageSaveRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPreviewDTO;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.storage.StorageIntegrationSupport;

import java.util.List;
import java.util.Map;

@Import(SkillPackageServicePostgresIntegrationTest.Fixtures.class)
class SkillPackageServicePostgresIntegrationTest extends PostgresSpringTestSupport {
  private static final String REPO = "https://git.example.com/team/tools.git";
  private static final String FIRST = "1".repeat(40);
  private static final String SECOND = "2".repeat(40);
  @Autowired private SkillPackageService service;
  @Autowired private FixtureSkillSource source;
  @Autowired private JdbcTemplate jdbc;
  @MockitoBean private StorageMaintenance maintenance;

  @Test
  void previewUpdateAndDeleteOneOwnerPackage() {
    source.reset();
    Long owner = StorageIntegrationSupport.createOwner(jdbc);
    Long other = StorageIntegrationSupport.createOwner(jdbc);
    source.publish(REPO, FIRST, skill("alpha"), skill("beta"), skill("other"));
    var patterns = List.of("alpha", "a*", "b?t*");
    var preview =
        service.preview(owner, new SkillPackagePreviewRequestDTO(null, REPO, null, null, patterns));
    assertThat(preview.skills())
        .extracting(SkillPreviewDTO::selected)
        .containsExactly(true, true, false);
    var secret = new SecretUpdate(SecretUpdate.Operation.SET, "synthetic-value");
    var create =
        new SkillPackageSaveRequestDTO(
            null,
            REPO,
            null,
            secret,
            patterns,
            "tools",
            "about",
            preview.commitId(),
            null,
            Map.of("TOOLS_KEY", secret));
    var saved = service.save(owner, create);
    assertThat(service.list(owner)).containsExactly(saved);
    assertThat(service.list(other)).isEmpty();
    assertThat(saved.toString()).doesNotContain(secret.value());
    assertThat(saved.envKeys()).containsExactly("TOOLS_KEY");
    assertThat(saved.accessToken().configured()).isTrue();
    assertThatThrownBy(() -> service.save(owner, create)).isInstanceOf(DomainException.class);
    assertThatThrownBy(() -> service.get(other, saved.id())).isInstanceOf(DomainException.class);
    int reads = source.reads.size();
    assertThatThrownBy(
            () ->
                service.preview(
                    owner,
                    new SkillPackagePreviewRequestDTO(saved.id(), "other/repo", null, null, null)))
        .isInstanceOf(DomainException.class);
    assertThat(source.reads).hasSize(reads);
    source.publish(REPO, SECOND, skill("alpha"));
    assertThatThrownBy(() -> service.save(owner, create))
        .isInstanceOf(DomainException.class)
        .hasMessageContaining("preview");
    var update =
        new SkillPackageSaveRequestDTO(
            saved.id(),
            null,
            null,
            null,
            null,
            "tools",
            "about",
            SECOND,
            saved.version(),
            Map.of("TOOLS_KEY", SecretUpdate.clear()));
    var updated = service.save(owner, update);
    assertThat(updated.includePatterns()).isEqualTo(patterns);
    assertThat(updated.envKeys()).isEmpty();
    assertThat(updated.version()).isEqualTo(saved.version() + 1);
    assertThat(updated.commitId()).isEqualTo(SECOND);
    assertThat(source.reads.getLast().token()).isEqualTo(secret.value());
    assertThatThrownBy(() -> service.save(owner, update)).isInstanceOf(DomainException.class);
    assertThatThrownBy(() -> service.delete(owner, saved.id(), saved.version()))
        .isInstanceOf(DomainException.class);
    assertThat(jdbc.queryForObject("select sum(ref_count) from storage_blob", Long.class)).isOne();
    source.afterRead =
        () -> jdbc.update("update skill_package set version=version+1 where id=?", saved.id());
    var racing =
        new SkillPackageSaveRequestDTO(
            saved.id(),
            null,
            null,
            null,
            null,
            "renamed",
            "about",
            SECOND,
            updated.version(),
            null);
    assertThatThrownBy(() -> service.save(owner, racing)).isInstanceOf(DomainException.class);
    assertThat(service.get(owner, saved.id()).name()).isEqualTo("tools");
    service.delete(owner, saved.id(), updated.version() + 1);
    assertThat(service.list(owner)).isEmpty();
    assertThat(jdbc.queryForObject("select sum(ref_count) from storage_blob", Long.class)).isZero();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from storage_upload where cleanup_requested_at is null",
                Long.class))
        .isZero();
  }

  private static Candidate skill(String name) {
    return new Candidate(
        "path-" + name, name, "about", List.of(new SourceFile("SKILL.md", false, new byte[] {1})));
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Fixtures {
    @Bean
    @Primary
    FixtureSkillSource fixtureSkillSource() {
      return new FixtureSkillSource();
    }
  }
}
