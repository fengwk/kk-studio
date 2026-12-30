package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.SkillLibraryService;
import fun.fengwk.kkstudio.platform.catalog.SkillTestData;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRemovalConfirmationDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositoryPreviewRequestDTO;
import fun.fengwk.kkstudio.platform.catalog.skill.dto.SkillRepositorySaveRequestDTO;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentSessionListener;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.orchestration.skill.EnvironmentSkillPlan;
import fun.fengwk.kkstudio.platform.orchestration.skill.EnvironmentSkillRefresh;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Skill retention rules and refresh fan-out over the real ChatSpace relations. */
@Import(EnvironmentSkillRefreshPostgresIntegrationTest.SharedBackends.class)
class EnvironmentSkillRefreshPostgresIntegrationTest extends WebPostgresTestSupport {

  private static final String REPOSITORY = "https://git.example.com/refresh/skills.git";
  private static final String COMMIT_1 = "1".repeat(40);
  private static final String COMMIT_2 = "2".repeat(40);
  private static final String MODEL_CONFIG =
      "{\"limit\":{\"context\":32768,\"output\":4096},\"abilities\":{\"tools\":true,"
          + "\"reasoning\":false,\"inputModalities\":[\"TEXT\"]},\"pricing\":{\"base\":"
          + "{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\",\"cacheWrite\":\"0\","
          + "\"cacheWriteByTtl\":{},\"reasoning\":\"0\"},\"rules\":[],\"changes\":[]},"
          + "\"defaultVariant\":\"default\",\"variants\":[{\"id\":\"default\","
          + "\"promptCacheRetention\":\"NONE\"}]}";
  private static final InMemoryS3StorageService STORAGE = new InMemoryS3StorageService();
  private static final FixtureSource SOURCE = new FixtureSource();

  @Autowired private JdbcTemplate jdbc;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private StudioAccountService accounts;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceShares chatShares;
  @Autowired private AgentService agents;
  @Autowired private SkillLibraryService skills;
  @MockitoSpyBean private EnvironmentSkillRefresh refresh;
  @Autowired private EnvironmentSkillPlan plans;
  @Autowired private EnvironmentSessionListener sessionListener;

  @MockitoBean private SkillRelay relay;
  @MockitoSpyBean private EnvironmentHostRoutes routes;

  private final List<SyncCall> calls = new CopyOnWriteArrayList<>();

  private Long alice;
  private Long bob;
  private Long carol;
  private Long dave;
  private Long frank;
  private Long erin;
  private Long aliceHome;
  private Long aliceExtra;
  private Long aliceOffline;
  private Long bobHome;
  private Long bobOffline;
  private Long carolHome;
  private Long daveHome;
  private Long frankHome;
  private Long erinHome;
  private Long aliceSkill;
  private Long bobSkillK;
  private Long bobSkillL;
  private Long bobSkillK2;
  private Long bobSkillK3;
  private Long bobSkillM;
  private Long carolSkill;
  private Long daveSkill;
  private Long agentB;
  private Long agentC;
  private Long agentB2;
  private Long agentB3;
  private Long agentC1;
  private Long agentD;
  private Long bobModel;
  private Long space1;
  private Long space2;
  private Long space3;

  private record SyncCall(Long environment, boolean refresh) {}

  @BeforeEach
  void setUp() throws Exception {
    STORAGE.clear();
    SOURCE.reset();
    calls.clear();
    when(relay.sync(any(HostStamp.class), anyList(), anyBoolean()))
        .thenAnswer(
            invocation -> {
              HostStamp stamp = invocation.getArgument(0);
              List<Long> required = invocation.getArgument(1);
              boolean refreshInstalled = invocation.getArgument(2);
              assertEquals(List.of(), required);
              calls.add(new SyncCall(stamp.environmentId().value(), refreshInstalled));
              return List.of();
            });
    buildFixture();
    awaitIdle();
    clearInvocations(relay, routes);
    calls.clear();
  }

  @Test
  void skillUpdateRefreshesOwnerSharedAndSharedAgentSpaces() throws Exception {
    SkillRepositoryDTO saved = createLibrary();
    SOURCE.publish(
        REPOSITORY,
        COMMIT_2,
        candidate("a", "Update Skill", "version 2"),
        candidate("b", "Other Skill", "version 1"));
    SkillRepositoryPreviewDTO preview =
        skills.preview(bob, new SkillRepositoryPreviewRequestDTO(saved.id(), null, null, null));
    skills.save(
        bob,
        new SkillRepositorySaveRequestDTO(
            saved.id(),
            null,
            null,
            null,
            preview.commitId(),
            preview.version(),
            List.of("a", "b"),
            null));

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome, frankHome), true);
  }

  @Test
  void skillDeletionRefreshesWithCleanupOnly() throws Exception {
    SkillRepositoryDTO saved = createLibrary();
    Long second = idOf(saved, "b");
    skills.save(
        bob,
        new SkillRepositorySaveRequestDTO(
            saved.id(),
            null,
            null,
            null,
            COMMIT_1,
            saved.version(),
            List.of("a"),
            List.of(new SkillRemovalConfirmationDTO(second, List.of()))));

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome, frankHome), false);
  }

  @Test
  void agentSkillRemovalRefreshesAffectedEnvironments() throws Exception {
    AgentDTO current = currentAgentB();
    AgentUpdateDTO update = update(current, List.of(), List.of(agentC));
    agents.updateAgent(bob, agentB, update);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome, frankHome), false);
  }

  @Test
  void addingSkillsDoesNotTriggerEnvironmentCleanup() throws Exception {
    AgentDTO current = currentAgentB();
    agents.updateAgent(
        bob, agentB, update(current, List.of(bobSkillK, bobSkillM), List.of(agentC)));
    awaitIdle();
    assertThat(calls).isEmpty();

    SOURCE.publish(REPOSITORY, COMMIT_1, candidate("new", "New Skill", "content"));
    SkillRepositoryPreviewDTO preview =
        skills.preview(bob, new SkillRepositoryPreviewRequestDTO(null, REPOSITORY, null, null));
    skills.save(
        bob,
        new SkillRepositorySaveRequestDTO(
            null, REPOSITORY, null, null, preview.commitId(), null, List.of("new"), null));
    awaitIdle();
    assertThat(calls).isEmpty();
  }

  @Test
  void agentDeletionRefreshesOwnerAndSharedAgentSpaces() throws Exception {
    AgentDTO current = currentAgentB();
    agents.deleteAgent(bob, agentB, current.getVersion());

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void agentDelegationRemovalRefreshesSharedAgentSpaces() throws Exception {
    AgentDTO current = currentAgentB();
    agents.updateAgent(bob, agentB, update(current, List.of(bobSkillK), List.of()));

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void userDisabledRefreshesOnlyOtherEnvironments() throws Exception {
    clearInvocations(routes);
    accounts.update(carol, null, null, null, false);
    verify(refresh).revoked(new PlatformAccessRevokedEvent.UserDisabled(carol));

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome), false);
    verify(routes, never()).ready(EnvironmentId.of(carolHome));
  }

  @Test
  void sharingEnvironmentRefreshesAllMemberEnvironments() throws Exception {
    chatShares.share(alice, space1, AssetKind.ENVIRONMENT, aliceExtra);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void unsharingEnvironmentRefreshesAllMemberEnvironments() throws Exception {
    chatShares.unshare(alice, space1, AssetKind.ENVIRONMENT, aliceHome);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void sharingAgentRefreshesAllMemberEnvironments() throws Exception {
    chatShares.share(bob, space1, AssetKind.AGENT, agentB2);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void unsharingAgentRefreshesAllMemberEnvironments() throws Exception {
    chatShares.unshare(bob, space1, AssetKind.AGENT, agentB);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void addingMemberRefreshesNewMemberEnvironment() throws Exception {
    chatSpaces.putMember(alice, space1, erin, Role.MEMBER);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome, erinHome), false);
  }

  @Test
  void removingMemberRefreshesRemainingAndRemovedEnvironments() throws Exception {
    chatSpaces.removeMember(alice, space1, bob);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void archivingSpaceRefreshesAllMemberEnvironments() throws Exception {
    var space = chatSpaces.requireMember(alice, space1);
    chatSpaces.setArchived(alice, space1, space.version(), true);

    awaitIdle();
    assertCalls(Set.of(aliceHome, aliceExtra, bobHome, carolHome), false);
  }

  @Test
  void onlineRefreshesOnlyReadyEnvironment() throws Exception {
    environmentConnection(aliceOffline);
    clearInvocations(routes);
    calls.clear();

    sessionListener.onEnvironmentCapabilitiesApplied(
        EnvironmentId.of(aliceOffline), Set.of("file"));
    sessionListener.onEnvironmentCapabilitiesApplied(EnvironmentId.of(bobOffline), Set.of("file"));

    awaitIdle();
    assertCalls(Set.of(aliceOffline), false);
  }

  @Test
  void unsharedEnvironmentAllowsOwnerAndSharedAgentClosureSkills() {
    jdbc.update(
        "insert into agent_subagent(agent_id,subagent_id,owner_user_id) values (?,?,?)",
        agentC,
        agentB,
        bob);

    assertThat(allowed(aliceExtra))
        .containsExactlyInAnyOrder(aliceSkill, bobSkillK, bobSkillL, carolSkill);
    assertThat(allowed(aliceHome))
        .containsExactlyInAnyOrder(
            aliceSkill, bobSkillK, bobSkillL, bobSkillK2, bobSkillK3, bobSkillM, carolSkill);
    assertThat(allowed(erinHome)).isEmpty();
  }

  private AgentDTO currentAgentB() {
    return agents.listAgents(bob).stream()
        .filter(agent -> agent.getId().equals(agentB))
        .findFirst()
        .orElseThrow();
  }

  private Set<Long> allowed(Long environment) {
    return plans.allowed(environment).stream()
        .map(SkillPlanSource.Asset::id)
        .collect(Collectors.toSet());
  }

  private void buildFixture() {
    alice = accounts.create("refresh-alice", "password-123", StudioRole.USER).id();
    bob = accounts.create("refresh-bob", "password-123", StudioRole.USER).id();
    carol = accounts.create("refresh-carol", "password-123", StudioRole.USER).id();
    dave = accounts.create("refresh-dave", "password-123", StudioRole.USER).id();
    frank = accounts.create("refresh-frank", "password-123", StudioRole.USER).id();
    erin = accounts.create("refresh-erin", "password-123", StudioRole.USER).id();
    jdbc.update("update studio_user set disabled_at=current_timestamp where id=?", dave);

    aliceHome = environment(alice, "alice-home", true);
    aliceExtra = environment(alice, "alice-extra", true);
    aliceOffline = environment(alice, "alice-offline", false);
    bobHome = environment(bob, "bob-home", true);
    bobOffline = environment(bob, "bob-offline", false);
    carolHome = environment(carol, "carol-home", true);
    daveHome = environment(dave, "dave-home", false);
    frankHome = environment(frank, "frank-home", true);
    erinHome = environment(erin, "erin-home", true);

    Long providerId = nextId();
    bobModel = nextId();
    jdbc.update(
        "insert into provider(id,owner_user_id,name,kind)"
            + " values (?,?,'bob-provider','openai')",
        providerId,
        bob);
    jdbc.update(
        "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config)"
            + " values (?,?,'bob-model','MODEL',?,'bob-wire',?::jsonb)",
        bobModel,
        bob,
        providerId,
        MODEL_CONFIG);

    aliceSkill = SkillTestData.insertSkill(jdbcClient, alice, "alice-skill");
    bobSkillK = SkillTestData.insertSkill(jdbcClient, bob, "bob-k");
    bobSkillL = SkillTestData.insertSkill(jdbcClient, bob, "bob-l");
    bobSkillK2 = SkillTestData.insertSkill(jdbcClient, bob, "bob-k2");
    bobSkillK3 = SkillTestData.insertSkill(jdbcClient, bob, "bob-k3");
    bobSkillM = SkillTestData.insertSkill(jdbcClient, bob, "bob-m");
    carolSkill = SkillTestData.insertSkill(jdbcClient, carol, "carol-skill");
    daveSkill = SkillTestData.insertSkill(jdbcClient, dave, "dave-skill");

    localAgent(alice, aliceHome, "alice-agent", List.of(aliceSkill), List.of());
    agentC = builtinAgent(bob, "bob-subagent", List.of(bobSkillL), List.of());
    agentB = builtinAgent(bob, "bob-agent", List.of(bobSkillK), List.of(agentC));
    agentB2 = localAgent(bob, bobHome, "bob-agent-2", List.of(bobSkillK2), List.of());
    agentB3 = localAgent(bob, bobHome, "bob-agent-3", List.of(bobSkillK3), List.of());
    localAgent(bob, bobHome, "bob-unshared", List.of(bobSkillM), List.of());
    agentC1 = localAgent(carol, carolHome, "carol-agent", List.of(carolSkill), List.of());
    agentD = localAgent(dave, daveHome, "dave-agent", List.of(daveSkill), List.of());

    space1 = chatSpaces.create(alice, "Refresh One").id();
    member(space1, bob);
    member(space1, carol);
    member(space1, dave);
    shareEnvironment(space1, aliceHome, alice);
    shareAgent(space1, agentB, bob);
    shareAgent(space1, agentC1, carol);
    shareAgent(space1, agentD, dave);

    space2 = chatSpaces.create(bob, "Refresh Two").id();
    member(space2, frank);
    shareAgent(space2, agentB2, bob);

    space3 = chatSpaces.create(bob, "Refresh Archived").id();
    member(space3, erin);
    shareAgent(space3, agentB3, bob);
    jdbc.update("update chat_space set archived_at=statement_timestamp() where id=?", space3);
  }

  private SkillRepositoryDTO createLibrary() {
    SOURCE.publish(
        REPOSITORY,
        COMMIT_1,
        candidate("a", "Update Skill", "version 1"),
        candidate("b", "Other Skill", "version 1"));
    SkillRepositoryPreviewDTO preview =
        skills.preview(bob, new SkillRepositoryPreviewRequestDTO(null, REPOSITORY, null, null));
    return skills
        .save(
            bob,
            new SkillRepositorySaveRequestDTO(
                null, REPOSITORY, null, null, preview.commitId(), null, List.of("a", "b"), null))
        .orElseThrow();
  }

  private static Long idOf(SkillRepositoryDTO repository, String path) {
    return repository.skills().stream()
        .filter(skill -> skill.path().equals(path))
        .findFirst()
        .orElseThrow()
        .id();
  }

  private AgentUpdateDTO update(AgentDTO current, List<Long> skillIds, List<Long> subagentIds) {
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(current.getVersion());
    update.setDriver(current.getDriver());
    update.setSkillIds(skillIds);
    update.setSubagentIds(subagentIds);
    update.setUseProjectSkills(current.isUseProjectSkills());
    if ("builtin".equals(current.getDriver())) {
      update.setDefaultModelId(current.getDefaultModelId());
      update.setVariant(current.getVariant());
      update.setSystemPrompt(current.getSystemPrompt());
      update.setTools(current.getTools());
    } else {
      update.setEnvironmentId(current.getEnvironmentId());
      update.setRuntime(current.getRuntime());
    }
    return update;
  }

  private Long environment(Long owner, String name, boolean ready) {
    Long id = nextId();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config) values (?,?,?,'{}'::jsonb)",
        id,
        owner,
        name + "-" + id.toString().substring(0, 8));
    if (ready) {
      environmentConnection(id);
    }
    return id;
  }

  private void environmentConnection(Long environment) {
    String metadata =
        "{\"daemonVersion\":\"fixture-daemon\",\"hostInfo\":{\"operatingSystem\":\"linux\","
            + "\"timeZone\":\"UTC\",\"userName\":\"fixture\",\"homeDirectory\":\"/srv/fixture-home\","
            + "\"tempDirectory\":\"/tmp\",\"architecture\":\"amd64\"}}";
    jdbc.update(
        """
        insert into environment_connection (
            environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
            daemon_public_key, status, ready_metadata, last_seen_at, lease_until
        ) values (?, ?, gen_random_uuid(), ?, ?, decode(repeat('01', 32), 'hex'), 'READY', ?::jsonb,
            statement_timestamp(), statement_timestamp() + interval '1 hour')
        """,
        environment,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        metadata);
  }

  private Long localAgent(
      Long owner, Long environment, String name, List<Long> skillIds, List<Long> subagentIds) {
    Long id = nextId();
    jdbc.update(
        "insert into agent(id,owner_user_id,name,driver,environment_id,runtime)"
            + " values (?,?,?,'local',?,'claude')",
        id,
        owner,
        name,
        environment);
    linkAgent(owner, id, skillIds, subagentIds);
    return id;
  }

  private Long builtinAgent(Long owner, String name, List<Long> skillIds, List<Long> subagentIds) {
    Long id = nextId();
    jdbc.update(
        "insert into agent(id,owner_user_id,name,driver,default_model_id,variant)"
            + " values (?,?,?,'builtin',?,'default')",
        id,
        owner,
        name,
        bobModel);
    linkAgent(owner, id, skillIds, subagentIds);
    return id;
  }

  private void linkAgent(Long owner, Long id, List<Long> skillIds, List<Long> subagentIds) {
    for (int position = 0; position < skillIds.size(); position++) {
      jdbc.update(
          "insert into agent_skill(agent_id,skill_id,owner_user_id,position) values (?,?,?,?)",
          id,
          skillIds.get(position),
          owner,
          position);
    }
    for (Long subagent : subagentIds) {
      jdbc.update(
          "insert into agent_subagent(agent_id,subagent_id,owner_user_id) values (?,?,?)",
          id,
          subagent,
          owner);
    }
  }

  private void member(Long space, Long user) {
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'MEMBER')", space, user);
  }

  private void shareEnvironment(Long space, Long environment, Long owner) {
    jdbc.update(
        "insert into chat_space_environment(space_id,environment_id,shared_by_user_id)"
            + " values (?,?,?)",
        space,
        environment,
        owner);
  }

  private void shareAgent(Long space, Long agent, Long owner) {
    jdbc.update(
        "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (?,?,?)",
        space,
        agent,
        owner);
  }

  private void assertCalls(Set<Long> expected, boolean refreshInstalled) {
    assertThat(calls).hasSize(expected.size());
    assertThat(calls).allSatisfy(call -> assertThat(call.refresh()).isEqualTo(refreshInstalled));
    assertThat(calls.stream().map(SyncCall::environment).collect(Collectors.toSet()))
        .isEqualTo(expected);
  }

  private void awaitIdle() throws Exception {
    Field field = EnvironmentSkillRefresh.class.getDeclaredField("executor");
    field.setAccessible(true);
    ThreadPoolExecutor executor = (ThreadPoolExecutor) field.get(refresh);
    // AFTER_COMMIT schedules synchronously. Fence every FIFO worker after those submissions.
    var barrier = new CyclicBarrier(executor.getMaximumPoolSize() + 1);
    for (int i = 0; i < executor.getMaximumPoolSize(); i++) {
      executor.submit(() -> barrier.await(10, TimeUnit.SECONDS));
    }
    barrier.await(10, TimeUnit.SECONDS);
  }

  private static SkillSource.Candidate candidate(String path, String name, String content) {
    return new SkillSource.Candidate(
        path, name, "about " + name, content.getBytes(StandardCharsets.UTF_8));
  }

  /** Gives the context one in-memory object store and one deterministic upstream. */
  static class SharedBackends implements BeanPostProcessor {
    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
      if (bean instanceof S3StorageService) {
        return STORAGE;
      }
      return bean instanceof SkillSource ? SOURCE : bean;
    }
  }

  private static final class FixtureSource implements SkillSource {
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    void publish(String repository, String commit, Candidate... skills) {
      snapshots.put(repository, new Snapshot(repository, "main", commit, List.of(skills)));
    }

    void reset() {
      snapshots.clear();
    }

    @Override
    public Snapshot read(String repository, String branch, String token) {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      Snapshot snapshot = Objects.requireNonNull(snapshots.get(repository), repository);
      return new Snapshot(
          snapshot.repository(),
          branch == null ? snapshot.branch() : branch,
          snapshot.commit(),
          snapshot.skills());
    }
  }
}
