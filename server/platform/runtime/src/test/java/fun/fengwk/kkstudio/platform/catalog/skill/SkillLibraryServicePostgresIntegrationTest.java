package fun.fengwk.kkstudio.platform.catalog.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.SkillLibraryService;
import fun.fengwk.kkstudio.platform.catalog.skill.FixtureSkillSource.Read;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillAgentDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillChange;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalConfirmationDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositorySaveRequestDTO;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.StorageIntegrationSupport;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 技能库在真实 PostgreSQL 事务上的授权、确认、并发与 Blob 生命周期。 */
@Import(SkillLibraryServicePostgresIntegrationTest.Fixtures.class)
class SkillLibraryServicePostgresIntegrationTest extends PostgresSpringTestSupport {

  private static final String REPOSITORY = "https://git.example.com/team/skills.git";
  private static final String OTHER_REPOSITORY = "https://git.example.com/team/more.git";
  private static final String COMMIT_1 = "1".repeat(40);
  private static final String COMMIT_2 = "2".repeat(40);
  private static final String TOKEN = "fixture-token-value";

  @Autowired private SkillLibraryService service;
  @Autowired private FixtureSkillSource source;
  @Autowired private RecordedEvents events;
  @Autowired private InMemoryS3StorageService s3;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  // 引用计数断言需要保留已释放的行，因此停用后台回收。
  @MockitoBean private StorageMaintenance storageMaintenance;

  private Long owner;

  @BeforeEach
  void setUp() {
    source.reset();
    events.received.clear();
    s3.clear();
    owner = StorageIntegrationSupport.createOwner(jdbc);
  }

  @AfterEach
  void storageIoStaysOutsideTransactions() {
    assertThat(s3.networkCalls())
        .noneMatch(InMemoryS3StorageService.NetworkCall::transactionActive);
  }

  @Test
  void updatesEverySelectedSkillTogetherAndKeepsOnlyTheCurrentPackage() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"), skill("b", "beta", "b1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a", "b");
    Long oldA = blobOf("alpha");
    Long sameB = blobOf("beta");
    assertThat(created.version()).isZero();
    assertThat(created.accessToken().configured()).isFalse();
    assertThat(refCount(oldA)).isEqualTo(1);
    assertThat(service.list(owner)).containsExactly(created);

    source.publish(
        REPOSITORY,
        COMMIT_2,
        skill("a", "renamed", "a2"),
        skill("b", "beta", "b1"),
        skill("c", "gamma", "c1"));
    var preview = service.preview(owner, check(created.id()));
    assertThat(preview.commitId()).isEqualTo(COMMIT_2);
    assertThat(preview.version()).isEqualTo(created.version());
    assertThat(preview.skills())
        .extracting(SkillPreviewDTO::skillId, SkillPreviewDTO::name, SkillPreviewDTO::change)
        .containsExactly(
            tuple(idOf(created, "a"), "renamed", SkillChange.CHANGED),
            tuple(idOf(created, "b"), "beta", SkillChange.UNCHANGED),
            tuple(null, "gamma", SkillChange.AVAILABLE));

    SkillRepositoryDTO updated =
        service.save(owner, update(created, COMMIT_2, List.of("a", "b"))).orElseThrow();
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.commitId()).isEqualTo(COMMIT_2);
    assertThat(updated.skills())
        .extracting(SkillDTO::id, SkillDTO::name)
        .containsExactly(tuple(idOf(created, "a"), "renamed"), tuple(idOf(created, "b"), "beta"));
    assertThat(refCount(oldA)).isZero();
    assertThat(refCount(blobOf("renamed"))).isEqualTo(1);
    assertThat(blobOf("beta")).isEqualTo(sameB);
    assertThat(refCount(sameB)).isEqualTo(1);
    assertThat(events.received).containsExactly(new SkillLibraryChanged(owner, true));
  }

  @Test
  void addingOnlyNewSkillsDoesNotPublishSkillLibraryChange() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a");
    assertThat(events.received).isEmpty();

    source.publish(REPOSITORY, COMMIT_2, skill("a", "alpha", "a1"), skill("b", "beta", "b1"));
    service.save(owner, update(created, COMMIT_2, List.of("a", "b")));
    assertThat(events.received).isEmpty();
  }

  @Test
  void existingRepositoryTreatsEmptyBranchAsSavedBranch() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    source.publish(OTHER_REPOSITORY, COMMIT_1, skill("a", "other", "a1"));
    SkillRepositoryDTO created =
        service
            .save(
                owner,
                new SkillRepositorySaveRequestDTO(
                    null, REPOSITORY, "dev", null, COMMIT_1, null, List.of("a"), null))
            .orElseThrow();
    assertThat(created.branch()).isEqualTo("dev");
    source.reads.clear();

    assertThat(
            service
                .preview(owner, new SkillRepositoryPreviewRequestDTO(created.id(), null, "", null))
                .branch())
        .isEqualTo("dev");
    assertThat(source.reads).containsExactly(new Read(REPOSITORY, "dev", null));
    source.reads.clear();

    service.save(
        owner,
        new SkillRepositorySaveRequestDTO(
            created.id(), null, "", null, COMMIT_1, 0L, List.of("a"), null));
    assertThat(source.reads).containsExactly(new Read(REPOSITORY, "dev", null));
    source.reads.clear();

    SkillRepositoryDTO fresh =
        service
            .save(
                owner,
                new SkillRepositorySaveRequestDTO(
                    null, OTHER_REPOSITORY, "", null, COMMIT_1, null, List.of("a"), null))
            .orElseThrow();
    assertThat(source.reads).containsExactly(new Read(OTHER_REPOSITORY, null, null));
    assertThat(fresh.branch()).isEqualTo("main");
  }

  @Test
  void savedTokenIsNeverReturnedAndOnlySentToTheSavedAddress() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SecretUpdate set = new SecretUpdate(SecretUpdate.Operation.SET, TOKEN);
    SkillRepositoryDTO created =
        service
            .save(
                owner,
                new SkillRepositorySaveRequestDTO(
                    null, REPOSITORY, null, set, COMMIT_1, null, List.of("a"), null))
            .orElseThrow();
    assertThat(created.accessToken().configured()).isTrue();
    assertThat(created.toString()).doesNotContain(TOKEN);

    source.reads.clear();
    assertThat(service.preview(owner, check(created.id())).toString()).doesNotContain(TOKEN);
    assertThat(source.reads).containsExactly(new Read(REPOSITORY, "main", TOKEN));

    source.reads.clear();
    assertConflict(
        "SKILL_REPOSITORY_ADDRESS_IMMUTABLE",
        () ->
            service.preview(
                owner,
                new SkillRepositoryPreviewRequestDTO(
                    created.id(), "https://attacker.example.com/a/b.git", null, null)));
    assertConflict(
        "SKILL_REPOSITORY_ADDRESS_IMMUTABLE",
        () ->
            service.save(
                owner,
                new SkillRepositorySaveRequestDTO(
                    created.id(),
                    "https://attacker.example.com/a/b.git",
                    null,
                    null,
                    COMMIT_1,
                    0L,
                    List.of("a"),
                    null)));
    assertThat(source.reads).isEmpty();

    SkillRepositoryDTO cleared =
        service
            .save(
                owner,
                new SkillRepositorySaveRequestDTO(
                    created.id(),
                    null,
                    "dev",
                    SecretUpdate.clear(),
                    COMMIT_1,
                    0L,
                    List.of("a"),
                    null))
            .orElseThrow();
    assertThat(source.reads).containsExactly(new Read(REPOSITORY, "dev", null));
    assertThat(cleared.accessToken().configured()).isFalse();
    assertThat(cleared.branch()).isEqualTo("dev");
  }

  @Test
  void anotherUserCannotSeeOrChangeTheRepository() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SkillRepositoryDTO mine = create(REPOSITORY, COMMIT_1, "a");
    Long other = StorageIntegrationSupport.createOwner(jdbc);
    source.reads.clear();

    assertThat(service.list(other)).isEmpty();
    assertCode(DomainErrorCode.NOT_FOUND, () -> service.preview(other, check(mine.id())));
    assertCode(
        DomainErrorCode.NOT_FOUND, () -> service.save(other, update(mine, COMMIT_1, List.of("a"))));
    assertCode(
        DomainErrorCode.NOT_FOUND,
        () -> service.save(other, update(mine, null, List.of(), removal(mine, "a"))));
    assertThat(source.reads).isEmpty();
    assertThat(service.list(owner)).containsExactly(mine);

    // 名称与地址只在同一所有者内唯一；相同内容共享 Blob，各持一次引用。
    service.save(other, createRequest(REPOSITORY, COMMIT_1, "a"));
    assertThat(refCount(blobOf("alpha"))).isEqualTo(2);
  }

  @Test
  void removingASkillRequiresConfirmingExactlyTheAgentsUsingIt() {
    source.publish(
        REPOSITORY,
        COMMIT_1,
        skill("a", "alpha", "a1"),
        skill("b", "beta", "b1"),
        skill("c", "gamma", "c1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a", "b", "c");
    Long first = agent("first");
    Long second = agent("second");
    Long unaffected = agent("unaffected");
    useSkills(first, idOf(created, "a"), idOf(created, "b"), idOf(created, "c"));
    useSkills(unaffected, idOf(created, "a"));
    source.publish(REPOSITORY, COMMIT_2, skill("a", "alpha", "a2"), skill("c", "gamma", "c1"));

    SkillPreviewDTO removed =
        service.preview(owner, check(created.id())).skills().stream()
            .filter(skill -> skill.change() == SkillChange.REMOVED)
            .findFirst()
            .orElseThrow();
    assertThat(removed.skillId()).isEqualTo(idOf(created, "b"));
    assertThat(removed.agents()).containsExactly(new SkillAgentDTO(first, "first"));

    // 预览之后出现的引用不在确认范围内，全部内容保持不变。
    useSkills(second, idOf(created, "b"));
    DomainException conflict =
        assertConflict(
            "SKILL_REMOVAL_NOT_CONFIRMED",
            () ->
                service.save(
                    owner,
                    update(created, COMMIT_2, List.of("a", "c"), removal(created, "b", first))));
    assertThat(conflict.errors())
        .containsEntry(
            "removals",
            List.of(
                new SkillRemovalDTO(
                    idOf(created, "b"),
                    "beta",
                    List.of(
                        new SkillAgentDTO(first, "first"), new SkillAgentDTO(second, "second")))));
    assertThat(service.list(owner)).containsExactly(created);
    assertThat(agentVersion(first)).isZero();
    assertNoUnreleasedUploads();

    // 未确认、多确认与确认已消失的引用同样拒绝。
    assertConflict(
        "SKILL_REMOVAL_NOT_CONFIRMED",
        () -> service.save(owner, update(created, COMMIT_2, List.of("a", "c"))));
    assertConflict(
        "SKILL_REMOVAL_NOT_CONFIRMED",
        () ->
            service.save(
                owner,
                update(
                    created,
                    COMMIT_2,
                    List.of("a", "c"),
                    removal(created, "b", first, second, unaffected))));

    Long betaBlob = blobOf("beta");
    service.save(
        owner, update(created, COMMIT_2, List.of("a", "c"), removal(created, "b", first, second)));
    assertThat(skillsOf(first)).containsExactly(idOf(created, "a"), idOf(created, "c"));
    assertThat(skillsOf(second)).isEmpty();
    assertThat(skillsOf(unaffected)).containsExactly(idOf(created, "a"));
    assertThat(agentVersion(first)).isEqualTo(1);
    assertThat(agentVersion(second)).isEqualTo(1);
    assertThat(agentVersion(unaffected)).isZero();
    assertThat(refCount(betaBlob)).isZero();
  }

  @Test
  void duplicateSelectionsAndConflictingConfirmationsNeverOverwriteEachOther() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    assertCode(DomainErrorCode.VALIDATION, () -> create(REPOSITORY, COMMIT_1, "a", "a"));
    var created = create(REPOSITORY, COMMIT_1, "a");
    var agent = agent("agent");
    useSkills(agent, idOf(created, "a"));
    assertCode(
        DomainErrorCode.VALIDATION,
        () ->
            service.save(
                owner,
                update(
                    created,
                    null,
                    List.of(),
                    removal(created, "a"),
                    removal(created, "a", agent))));
    assertCode(
        DomainErrorCode.VALIDATION,
        () ->
            service.save(
                owner, update(created, null, List.of(), removal(created, "a", agent, agent))));
    assertThat(service.list(owner)).containsExactly(created);
    assertThat(skillsOf(agent)).containsExactly(idOf(created, "a"));
  }

  @Test
  void emptySelectionDeletesTheRepositoryWithoutReadingUpstream() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a");
    Long agent = agent("user");
    useSkills(agent, idOf(created, "a"));
    Long blob = blobOf("alpha");
    source.reset();
    events.received.clear();

    assertConflict(
        "SKILL_REMOVAL_NOT_CONFIRMED", () -> service.save(owner, update(created, null, List.of())));
    assertThat(service.list(owner)).containsExactly(created);
    assertThat(events.received).isEmpty();

    assertThat(service.save(owner, update(created, null, List.of(), removal(created, "a", agent))))
        .isEmpty();
    assertThat(source.reads).isEmpty();
    assertThat(service.list(owner)).isEmpty();
    assertThat(skillsOf(agent)).isEmpty();
    assertThat(agentVersion(agent)).isEqualTo(1);
    assertThat(refCount(blob)).isZero();
    assertThat(events.received).containsExactly(new SkillLibraryChanged(owner, false));
  }

  @Test
  void aNewerCommitOrStaleVersionMustBePreviewedAgain() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a");
    source.publish(REPOSITORY, COMMIT_2, skill("a", "alpha", "a2"));

    assertConflict(
        "SKILL_REPOSITORY_CHANGED",
        () -> service.save(owner, update(created, COMMIT_1, List.of("a"))));
    service.save(owner, update(created, COMMIT_2, List.of("a")));
    assertCode(
        DomainErrorCode.VERSION_CONFLICT,
        () -> service.save(owner, update(created, COMMIT_2, List.of("a"))));
    assertCode(
        DomainErrorCode.VERSION_CONFLICT,
        () -> service.save(owner, update(created, null, List.of(), removal(created, "a"))));
  }

  @Test
  void namesAreExactWithinAnOwnerAndCanBeSwappedInOneUpdate() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "review", "a1"), skill("b", "Review", "b1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a", "b");
    source.publish(REPOSITORY, COMMIT_2, skill("a", "Review", "a2"), skill("b", "review", "b2"));
    SkillRepositoryDTO swapped =
        service.save(owner, update(created, COMMIT_2, List.of("a", "b"))).orElseThrow();
    assertThat(swapped.skills())
        .extracting(SkillDTO::id, SkillDTO::name)
        .containsExactly(tuple(idOf(created, "a"), "Review"), tuple(idOf(created, "b"), "review"));

    source.publish(
        OTHER_REPOSITORY, COMMIT_1, skill("x", "fresh", "x1"), skill("y", "review", "y1"));
    assertCode(
        DomainErrorCode.DUPLICATE,
        () -> service.save(owner, createRequest(OTHER_REPOSITORY, COMMIT_1, "x", "y")));
    assertCode(
        DomainErrorCode.DUPLICATE,
        () -> service.save(owner, createRequest(REPOSITORY, COMMIT_2, "a")));
    assertThat(service.list(owner)).containsExactly(swapped);
    assertNoUnreleasedUploads();
  }

  @Test
  void aFailedPackageUploadReleasesTheOnesAlreadyStored() {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"), skill("b", "beta", "b1"));
    AtomicInteger copies = new AtomicInteger();
    s3.setCopyInFlightHook(
        () -> {
          if (copies.incrementAndGet() == 2) {
            throw new IllegalStateException("fixture storage failure");
          }
        });
    assertThatThrownBy(() -> create(REPOSITORY, COMMIT_1, "a", "b"))
        .hasMessage("fixture storage failure");
    assertThat(copies).hasValue(2);
    assertThat(service.list(owner)).isEmpty();
    assertThat(events.received).isEmpty();
    assertNoUnreleasedUploads();
    assertThat(jdbc.queryForObject("select sum(ref_count) from storage_blob", Long.class)).isZero();
  }

  @Test
  void concurrentUpdatesFromOnePreviewHaveOneWinner() throws Exception {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a");
    source.publish(REPOSITORY, COMMIT_2, skill("a", "alpha", "a2"));
    CyclicBarrier bothRead = new CyclicBarrier(2);
    source.afterRead = () -> awaitBarrier(bothRead);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      var save = update(created, COMMIT_2, List.of("a"));
      Future<DomainErrorCode> left = executor.submit(() -> saveOutcome(save));
      Future<DomainErrorCode> right = executor.submit(() -> saveOutcome(save));
      assertThat(new DomainErrorCode[] {get(left), get(right)})
          .containsExactlyInAnyOrder(null, DomainErrorCode.VERSION_CONFLICT);
    } finally {
      executor.shutdownNow();
    }
    assertThat(service.list(owner).getFirst().version()).isEqualTo(1);
    assertThat(refCount(blobOf("alpha"))).isEqualTo(1);
    assertNoUnreleasedUploads();
  }

  @Test
  void deletionWaitsForAnInFlightReferenceAndThenRejects() throws Exception {
    source.publish(REPOSITORY, COMMIT_1, skill("a", "alpha", "a1"));
    SkillRepositoryDTO created = create(REPOSITORY, COMMIT_1, "a");
    Long agent = agent("late");
    CountDownLatch referenced = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> selecting =
          executor.submit(
              () ->
                  new TransactionTemplate(transactionManager)
                      .executeWithoutResult(
                          status -> {
                            jdbc.queryForList("select id from agent where id=? for update", agent);
                            useSkills(agent, idOf(created, "a"));
                            referenced.countDown();
                            awaitLatch(commit);
                          }));
      awaitLatch(referenced);
      Future<DomainException> deleting =
          executor.submit(
              () ->
                  assertThrows(
                      DomainException.class,
                      () ->
                          service.save(
                              owner, update(created, null, List.of(), removal(created, "a")))));
      awaitRowLockWaiter();
      commit.countDown();
      selecting.get(10, TimeUnit.SECONDS);
      assertThat(get(deleting).reason()).isEqualTo("SKILL_REMOVAL_NOT_CONFIRMED");
    } finally {
      commit.countDown();
      executor.shutdownNow();
    }
    assertThat(service.list(owner)).containsExactly(created);
    assertThat(skillsOf(agent)).containsExactly(idOf(created, "a"));
  }

  private SkillRepositoryDTO create(String repository, String commit, String... paths) {
    return service.save(owner, createRequest(repository, commit, paths)).orElseThrow();
  }

  private static SkillRepositorySaveRequestDTO createRequest(
      String repository, String commit, String... paths) {
    return new SkillRepositorySaveRequestDTO(
        null, repository, null, null, commit, null, List.of(paths), null);
  }

  private static SkillRepositorySaveRequestDTO update(
      SkillRepositoryDTO current,
      String commit,
      List<String> paths,
      SkillRemovalConfirmationDTO... removals) {
    return new SkillRepositorySaveRequestDTO(
        current.id(), null, null, null, commit, current.version(), paths, List.of(removals));
  }

  private static SkillRepositoryPreviewRequestDTO check(Long repositoryId) {
    return new SkillRepositoryPreviewRequestDTO(repositoryId, null, null, null);
  }

  private static SkillRemovalConfirmationDTO removal(
      SkillRepositoryDTO repository, String path, Long... agents) {
    return new SkillRemovalConfirmationDTO(idOf(repository, path), List.of(agents));
  }

  private static Long idOf(SkillRepositoryDTO repository, String path) {
    return repository.skills().stream()
        .filter(skill -> skill.path().equals(path))
        .findFirst()
        .orElseThrow()
        .id();
  }

  private static Candidate skill(String path, String name, String content) {
    return new Candidate(path, name, "about " + name, content.getBytes(StandardCharsets.UTF_8));
  }

  private DomainErrorCode saveOutcome(SkillRepositorySaveRequestDTO request) {
    try {
      service.save(owner, request);
      return null;
    } catch (DomainException error) {
      return error.code();
    }
  }

  private Long agent(String name) {
    Long environment = TestIds.next();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config) values(?,?,?,'{}')",
        environment,
        owner,
        name);
    Long agent = TestIds.next();
    jdbc.update(
        "insert into agent(id,owner_user_id,name,driver,environment_id,runtime)"
            + " values(?,?,?,'local',?,'claude')",
        agent,
        owner,
        name,
        environment);
    return agent;
  }

  private void useSkills(Long agent, Long... skills) {
    for (int position = 0; position < skills.length; position++) {
      jdbc.update(
          "insert into agent_skill(agent_id,skill_id,owner_user_id,position) values(?,?,?,?)",
          agent,
          skills[position],
          owner,
          position);
    }
  }

  private List<Long> skillsOf(Long agent) {
    return jdbc.queryForList(
        "select skill_id from agent_skill where agent_id=? order by position", Long.class, agent);
  }

  private long agentVersion(Long agent) {
    return jdbc.queryForObject("select version from agent where id=?", Long.class, agent);
  }

  private Long blobOf(String skillName) {
    return jdbc.queryForObject(
        "select blob_id from skill where owner_user_id=? and name=?", Long.class, owner, skillName);
  }

  private long refCount(Long blob) {
    return jdbc.queryForObject("select ref_count from storage_blob where id=?", Long.class, blob);
  }

  private void assertNoUnreleasedUploads() {
    assertThat(
            jdbc.queryForObject(
                "select count(*) from storage_upload where cleanup_requested_at is null",
                Long.class))
        .isZero();
  }

  /** 等待到有事务因行锁而阻塞在本容器中，之后再放行持锁方。 */
  private void awaitRowLockWaiter() throws InterruptedException {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
    while (jdbc.queryForObject(
            "select count(*) from pg_stat_activity where wait_event_type='Lock'"
                + " and query like 'select id from skill%'",
            Long.class)
        == 0) {
      assertThat(Instant.now()).as("deletion must wait for the reference").isBefore(deadline);
      Thread.sleep(20);
    }
  }

  private static void assertCode(DomainErrorCode code, Runnable action) {
    assertThat(assertThrows(DomainException.class, action::run).code()).isEqualTo(code);
  }

  private static DomainException assertConflict(String reason, Runnable action) {
    DomainException error = assertThrows(DomainException.class, action::run);
    assertThat(error.reason()).isEqualTo(reason);
    return error;
  }

  private static <T> T get(Future<T> future) throws Exception {
    return future.get(10, TimeUnit.SECONDS);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException error) {
      throw new IllegalStateException(error);
    }
  }

  private static void awaitBarrier(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
  }

  static class RecordedEvents {
    final List<SkillLibraryChanged> received = new CopyOnWriteArrayList<>();

    @EventListener
    void record(SkillLibraryChanged event) {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
      received.add(event);
    }
  }

  @TestConfiguration
  static class Fixtures {
    @Bean
    @Primary
    FixtureSkillSource fixtureSkillSource() {
      return new FixtureSkillSource();
    }

    @Bean
    RecordedEvents recordedSkillEvents() {
      return new RecordedEvents();
    }
  }
}
