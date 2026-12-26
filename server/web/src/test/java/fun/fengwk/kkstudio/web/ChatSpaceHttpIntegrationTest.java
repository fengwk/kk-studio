package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityRegistry;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.SkillTestData;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadataCodec;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes;
import fun.fengwk.kkstudio.platform.daemon.server.LeaseBindResult;
import fun.fengwk.kkstudio.platform.environment.preparation.SkillPlanSource;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization.Publication;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * ChatSpace routes and access-revocation behavior through the PostgreSQL-backed Web application.
 */
class ChatSpaceHttpIntegrationTest extends WebPostgresTestSupport {
  private static final String BASE = "/api/chat-spaces";
  private static final String ORIGIN = "http://localhost";

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private Clock clock;
  @Autowired private EnvironmentRegistry environmentRegistry;

  private MockMvc mvc;
  private Cookie administrator;
  private Cookie alice;
  private Cookie bob;
  private Cookie studioAdmin;
  private UUID aliceId;
  private UUID bobId;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    administrator =
        cookie(
            accounts
                .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
                .token());
    aliceId = accounts.create("chat-alice", "password-123", StudioRole.USER).id();
    bobId = accounts.create("chat-bob", "password-123", StudioRole.USER).id();
    accounts.create("chat-admin", "password-123", StudioRole.ADMIN);
    alice = cookie(accounts.login("chat-alice", "password-123").token());
    bob = cookie(accounts.login("chat-bob", "password-123").token());
    studioAdmin = cookie(accounts.login("chat-admin", "password-123").token());
  }

  @Test
  void defaultSpaceMembershipDirectoryVersionsAndStudioAdminBoundary() throws Exception {
    JsonNode defaultSpace =
        json(mvc.perform(get(BASE).cookie(alice)).andExpect(status().isOk()).andReturn());
    assertEquals(1, defaultSpace.size());
    String spaceId = defaultSpace.get(0).get("id").asText();
    assertEquals("My ChatSpace", defaultSpace.get(0).get("title").asText());
    assertEquals(aliceId.toString(), defaultSpace.get(0).get("defaultForUserId").asText());
    mvc.perform(get(BASE + "/" + spaceId + "/members").cookie(alice))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].userId").value(aliceId.toString()))
        .andExpect(jsonPath("$[0].role").value("OWNER"));

    mvc.perform(get(BASE + "/" + spaceId + "/members").cookie(studioAdmin))
        .andExpect(status().isNotFound());
    mvc.perform(get(BASE + "/" + spaceId + "/user-directory").cookie(studioAdmin))
        .andExpect(status().isNotFound());
    mvc.perform(get(BASE + "/" + spaceId + "/members").cookie(administrator))
        .andExpect(status().isNotFound());

    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), bob, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isNotFound());
    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    JsonNode members =
        json(
            mvc.perform(get(BASE + "/" + spaceId + "/members").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    boolean foundBobAsMember = false;
    for (JsonNode member : members) {
      if (member.get("userId").asText().equals(bobId.toString())) {
        foundBobAsMember = "MEMBER".equals(member.get("role").asText());
      }
    }
    assertTrue(foundBobAsMember);
    mvc.perform(
            patch(BASE + "/" + spaceId)
                .cookie(bob)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":\"0\",\"title\":\"Nope\"}"))
        .andExpect(status().isForbidden());

    JsonNode directory =
        json(
            mvc.perform(get(BASE + "/" + spaceId + "/user-directory").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    assertTrue(directory.size() >= 3);
    String aliceUsername = null;
    for (JsonNode entry : directory) {
      assertEquals(2, entry.size(), "the V1 user directory exposes only id and username");
      assertTrue(entry.has("id"));
      assertTrue(entry.has("username"));
      if (entry.get("id").asText().equals(aliceId.toString())) {
        aliceUsername = entry.get("username").asText();
      }
    }
    assertEquals("chat-alice", aliceUsername);

    mvc.perform(
            write(
                post(BASE + "/" + spaceId + "/groups"),
                alice,
                "{\"name\":\"Private group\",\"expectedTreeVersion\":\"0\"}"))
        .andExpect(status().isOk());
    String tree = BASE + "/" + spaceId + "/tree";
    mvc.perform(get(tree).cookie(administrator)).andExpect(status().isNotFound());
    mvc.perform(get(tree).cookie(bob))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.groups[0].name").value("Private group"))
        .andExpect(jsonPath("$.sessions").isEmpty());

    mvc.perform(
            write(
                patch(BASE + "/" + spaceId),
                alice,
                "{\"expectedVersion\":\"0\",\"title\":\"Renamed\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.title").value("Renamed"))
        .andExpect(jsonPath("$.version").value("1"));
    mvc.perform(
            write(
                patch(BASE + "/" + spaceId),
                alice,
                "{\"expectedVersion\":\"0\",\"title\":\"Stale\"}"))
        .andExpect(status().isConflict());
  }

  @Test
  void deletionRequiresConfirmationOfTheDisplayedAgentIdsAndReturnsNoContent() throws Exception {
    UUID skill = selectedSkill(aliceId, "review");
    String path = "/api/platform/skill-repositories";
    JsonNode repository =
        json(mvc.perform(get(path).cookie(alice)).andExpect(status().isOk()).andReturn()).get(0);
    var deletion =
        mapper
            .createObjectNode()
            .put("repositoryId", repository.get("id").asString())
            .put("expectedVersion", repository.get("version").asString());
    deletion.putArray("selectedPaths");
    JsonNode conflict =
        json(
            mvc.perform(write(post(path), alice, deletion.toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.reason").value("SKILL_REMOVAL_NOT_CONFIRMED"))
                .andExpect(jsonPath("$.errors.removals[0].skillId").value(skill.toString()))
                .andExpect(jsonPath("$.errors.removals[0].agents.length()").value(1))
                .andReturn());
    String agentId =
        conflict.path("errors").path("removals").get(0).path("agents").get(0).get("id").asString();
    deletion
        .putArray("confirmedRemovals")
        .addObject()
        .put("skillId", skill.toString())
        .putArray("agentIds")
        .add(agentId);
    mvc.perform(write(post(path), alice, deletion.toString())).andExpect(status().isNoContent());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from agent_skill where skill_id=?", Integer.class, skill));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "select version from agent where id=?", Long.class, UUID.fromString(agentId)));
    mvc.perform(get(path).cookie(alice))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
  }

  @Test
  void archivingPreventsNewUploadsAndLateReceiptsButKeepsExistingReads() {
    var spaces = context.getBean(ChatSpaceService.class);
    var uploads = context.getBean(TempRelayAuthorization.class);
    var space = spaces.create(aliceId, "Files");
    UUID env = environment(aliceId, "archive-files");
    var daemon =
        new RelayTypes.Daemon(
            env, UUID.randomUUID(), UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));
    String binding = "a".repeat(64);
    var saved = publication(env);
    var first =
        uploads.authorizeUpload(
            aliceId, space.id(), daemon, "/workspace", null, binding, saved.operationId());
    uploads.trackUpload(first);
    uploads.register(daemon, saved);
    var pending = publication(env);
    var inFlight =
        uploads.authorizeUpload(
            aliceId, space.id(), daemon, "/workspace", null, binding, pending.operationId());
    uploads.trackUpload(inFlight);
    var archived = spaces.setArchived(aliceId, space.id(), space.version(), true);
    assertEquals(
        saved.entryId(),
        uploads.authorizeRead(aliceId, space.id(), saved.entryId()).managedEntryId());
    assertEquals(
        "TEMP_RELAY_DENIED",
        assertThrows(
                DomainException.class,
                () ->
                    uploads.authorizeUpload(
                        aliceId,
                        space.id(),
                        daemon,
                        "/workspace",
                        null,
                        binding,
                        UUID.randomUUID()))
            .reason());
    assertEquals(
        "SPACE_ARCHIVED",
        assertThrows(DomainException.class, () -> uploads.register(daemon, pending)).reason());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from temp_upload where id = ?", Integer.class, pending.entryId()));
    spaces.setArchived(aliceId, space.id(), archived.version(), false);
    uploads.authorizeUpload(
        aliceId, space.id(), daemon, "/workspace", null, binding, UUID.randomUUID());
  }

  private Publication publication(UUID env) {
    UUID entry = UUID.randomUUID();
    return new Publication(
        UUID.randomUUID(),
        entry,
        "notes.txt",
        "text/plain",
        5L,
        "b".repeat(64),
        ".kk-studio/temp/" + env + "/" + entry + "/notes.txt",
        clock.instant().plusSeconds(3600));
  }

  @Test
  void skillRetentionRequiresAnActiveReferenceAndOwnerOrCurrentMembership() throws Exception {
    var plans = context.getBean(SkillPlanSource.class);
    var spaces = context.getBean(ChatSpaceService.class);
    var shares = context.getBean(ChatSpaceShares.class);
    var space = spaces.create(aliceId, "Skill sharing").id();
    UUID env = environment(aliceId, "skill-env");
    UUID own = selectedSkill(aliceId, "review");
    UUID shared = selectedSkill(bobId, "review");
    SkillTestData.insertSkill(JdbcClient.create(jdbc), aliceId, "unused");
    assertEquals(List.of(own), plans.allowed(env).stream().map(SkillPlanSource.Asset::id).toList());
    spaces.putMember(aliceId, space, bobId, Role.MEMBER);
    assertEquals(List.of(own), plans.allowed(env).stream().map(SkillPlanSource.Asset::id).toList());
    shares.share(aliceId, space, AssetKind.ENVIRONMENT, env);
    assertEquals(
        Set.of(shared, own),
        plans.allowed(env).stream().map(SkillPlanSource.Asset::id).collect(Collectors.toSet()));
    String path = "/api/platform/environments/" + env;
    mvc.perform(get(path + "/installed-skills").cookie(bob)).andExpect(status().isNotFound());
    mvc.perform(write(post(path + "/sync-skills"), bob, "")).andExpect(status().isNotFound());
    mvc.perform(get("/api/platform/skill-repositories").cookie(bob))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].skills[0].id").value(shared.toString()));
    var archived =
        spaces.setArchived(aliceId, space, spaces.requireMember(aliceId, space).version(), true);
    assertEquals(List.of(own), plans.allowed(env).stream().map(SkillPlanSource.Asset::id).toList());
    spaces.setArchived(aliceId, space, archived.version(), false);
    jdbc.update("update studio_user set disabled_at=current_timestamp where id=?", bobId);
    assertEquals(List.of(own), plans.allowed(env).stream().map(SkillPlanSource.Asset::id).toList());
    jdbc.update("update studio_user set disabled_at=null where id=?", bobId);
    assertEquals(2, plans.allowed(env).size());
    spaces.removeMember(aliceId, space, bobId);
    assertEquals(List.of(own), plans.allowed(env).stream().map(SkillPlanSource.Asset::id).toList());
    jdbc.update("delete from agent_skill where skill_id=?", own);
    assertEquals(List.of(), plans.allowed(env));
  }

  private UUID selectedSkill(UUID owner, String name) {
    UUID skill = SkillTestData.insertSkill(JdbcClient.create(jdbc), owner, name);
    jdbc.update(
        "insert into agent_skill(owner_user_id,agent_id,skill_id,position) values(?,?,?,0)",
        owner,
        agent(owner, "test"),
        skill);
    return skill;
  }

  @Test
  void environmentSharingAcceptsOnlyAnOwnedAsset() throws Exception {
    String aliceSpace = createSpace(alice, "Alice's space");
    UUID aliceEnvironment = environment(aliceId, "alice-env");
    UUID privateEnvironment = environment(aliceId, "alice-private-env");
    UUID bobEnvironment = environment(bobId, "bob-env");
    mvc.perform(
            write(
                put(BASE + "/" + aliceSpace + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());

    mvc.perform(write(put(BASE + "/" + aliceSpace + "/environments/" + bobEnvironment), alice, ""))
        .andExpect(status().isNotFound());
    mvc.perform(
            write(put(BASE + "/" + aliceSpace + "/environments/" + aliceEnvironment), alice, ""))
        .andExpect(status().isOk());
    JsonNode shared =
        json(
            mvc.perform(get(BASE + "/" + aliceSpace + "/environments").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    boolean foundSharedEnvironment = false;
    boolean foundUnsharedEnvironment = false;
    for (JsonNode environment : shared) {
      if (environment.get("id").asText().equals(aliceEnvironment.toString())) {
        foundSharedEnvironment = environment.get("ownerId").asText().equals(aliceId.toString());
        assertTrue(environment.get("sharedInSpace").asBoolean());
      }
      if (environment.get("id").asText().equals(bobEnvironment.toString())) {
        foundUnsharedEnvironment = !environment.get("sharedInSpace").asBoolean();
      }
      assertFalse(environment.get("id").asText().equals(privateEnvironment.toString()));
    }
    assertTrue(foundSharedEnvironment);
    assertTrue(foundUnsharedEnvironment);
    mvc.perform(write(put(BASE + "/" + aliceSpace + "/environments/" + aliceEnvironment), bob, ""))
        .andExpect(status().isNotFound());
  }

  /** Ensure both owner and shared-space views apply the same lease freshness rules. */
  @Test
  void ownerAndSharedSpaceUseTheSameFreshnessProjection() throws Exception {
    String aliceSpace = createSpace(alice, "Environment status space");
    UUID readyEnvironment = environment(aliceId, "fresh-env");
    UUID expiredEnvironment = environment(aliceId, "expired-env");
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    Instant freshHeartbeat = now.minusSeconds(1);
    Instant validLease = now.plusSeconds(60);
    Instant expiredHeartbeat = now.minusSeconds(120);
    Instant expiredLease = now.minusSeconds(30);
    environmentConnection(readyEnvironment, freshHeartbeat, validLease);
    environmentConnection(expiredEnvironment, expiredHeartbeat, expiredLease);

    mvc.perform(
            write(
                put(BASE + "/" + aliceSpace + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    mvc.perform(
            write(put(BASE + "/" + aliceSpace + "/environments/" + readyEnvironment), alice, ""))
        .andExpect(status().isOk());

    JsonNode owned =
        json(
            mvc.perform(get("/api/platform/environments").cookie(alice))
                .andExpect(status().isOk())
                .andReturn());
    JsonNode space =
        json(
            mvc.perform(get(BASE + "/" + aliceSpace + "/environments").cookie(alice))
                .andExpect(status().isOk())
                .andReturn());
    JsonNode ownedReady = environmentById(space, readyEnvironment);
    JsonNode ownedExpired = environmentById(space, expiredEnvironment);
    assertEquals("READY", ownedReady.get("status").asText());
    assertEquals(validLease.toEpochMilli(), ownedReady.get("statusExpiresAt").asLong());
    assertEquals("OFFLINE", ownedExpired.get("status").asText());
    assertFalse(ownedExpired.hasNonNull("statusExpiresAt"));
    assertSameStatus(environmentById(owned, readyEnvironment), ownedReady);
    assertSameStatus(environmentById(owned, expiredEnvironment), ownedExpired);

    JsonNode shared =
        json(
            mvc.perform(get(BASE + "/" + aliceSpace + "/environments").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    JsonNode sharedReady = environmentById(shared, readyEnvironment);
    assertEquals(aliceId.toString(), sharedReady.get("ownerId").asText());
    assertTrue(sharedReady.get("sharedInSpace").asBoolean());
    assertSameStatus(ownedReady, sharedReady);
  }

  @Test
  void spaceMemberSeesNegotiatedEnvironmentCapabilityRegistryWithoutOwnerData() throws Exception {
    String spaceId = createSpace(alice, "Environment capability space");
    JsonNode created =
        json(
            mvc.perform(
                    write(
                        post("/api/platform/environments"),
                        alice,
                        """
                        {"name":"shared-capability-env","note":"owner-only-note","daemonConfig":{"bashExecutable":"/bin/bash","proxyUrl":"http://127.0.0.1:7890","lsp":{"servers":{"jdtls":{"enabled":true,"env":{},"command":["jdtls","--stdio"],"extensions":[".java"],"rootMarkers":["pom.xml"],"firstMatchMarkers":[".git"]}}}}}
                        """))
                .andExpect(status().isCreated())
                .andReturn());
    assertEquals(
        "~/.agents/AGENTS.md",
        created.path("daemonConfig").path("builtinAgentsMdPaths").path(0).asText());
    UUID environmentId = UUID.fromString(created.get("id").asText());
    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    mvc.perform(write(put(BASE + "/" + spaceId + "/environments/" + environmentId), alice, ""))
        .andExpect(status().isOk());

    JsonNode bindCode =
        json(
            mvc.perform(
                    write(
                        post("/api/platform/environments/" + environmentId + "/bind-codes"),
                        alice,
                        "{\"expectedVersion\":\"0\"}"))
                .andExpect(status().isOk())
                .andReturn());
    JsonNode binding =
        json(
            mvc.perform(
                    post("/api/daemon/bind")
                        .header("Origin", ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            "{\"environmentId\":\""
                                + environmentId
                                + "\",\"bindCode\":\""
                                + bindCode.get("code").asText()
                                + "\"}"))
                .andExpect(status().isOk())
                .andReturn());
    EnvironmentId id = EnvironmentId.of(environmentId);
    LeaseBindResult.Acquired lease =
        assertInstanceOf(
            LeaseBindResult.Acquired.class,
            environmentRegistry.tryAcquire(
                id,
                binding.get("daemonToken").asText(),
                UUID.randomUUID(),
                new byte[32],
                null,
                Duration.ofMinutes(5)));

    JsonNode connecting =
        environmentById(
            json(
                mvc.perform(get(BASE + "/" + spaceId + "/environments").cookie(bob))
                    .andExpect(status().isOk())
                    .andReturn()),
            environmentId);
    assertEquals("CONNECTING", connecting.get("status").asText());
    assertTrue(connecting.get("capabilities").isEmpty());

    assertTrue(
        environmentRegistry.markReady(
            id,
            lease.leaseToken(),
            new DaemonReadyMetadata(
                "2.0.0",
                new DaemonHostInfo(
                    DaemonOperatingSystem.LINUX,
                    "UTC",
                    "owner-only-user",
                    "/owner-only/home",
                    "/tmp",
                    "amd64")),
            Duration.ofMinutes(5)));
    Set<String> allCapabilities = EnvironmentCapabilityRegistry.names();
    String disabledCapability = allCapabilities.iterator().next();
    Set<String> negotiated =
        allCapabilities.stream()
            .filter(capability -> !capability.equals(disabledCapability))
            .collect(Collectors.toUnmodifiableSet());
    assertTrue(
        environmentRegistry.updateNegotiatedCapabilities(id, lease.leaseToken(), negotiated));

    JsonNode environments =
        json(
            mvc.perform(get(BASE + "/" + spaceId + "/environments").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    assertEquals(1, environments.size());
    JsonNode environment = environmentById(environments, environmentId);
    assertEquals("READY", environment.get("status").asText());
    JsonNode capabilities = environment.get("capabilities");
    assertEquals(allCapabilities.size(), capabilities.size());
    Set<String> returnedCapabilities = new HashSet<>();
    for (JsonNode capability : capabilities) {
      String name = capability.get("name").asText();
      assertTrue(returnedCapabilities.add(name), "duplicate capability: " + name);
      assertEquals(!name.equals(disabledCapability), capability.get("enabled").asBoolean());
    }
    assertEquals(allCapabilities, returnedCapabilities);
    for (String ownerOnlyField :
        List.of(
            "note",
            "relayOnly",
            "daemonConfig",
            "archivedAt",
            "version",
            "createdAt",
            "updatedAt",
            "lastSeenAt",
            "operatingSystem",
            "timeZone",
            "userName",
            "homeDirectory",
            "daemonVersion")) {
      assertFalse(
          environment.has(ownerOnlyField), "unexpected owner-only field: " + ownerOnlyField);
    }
    assertFalse(environments.toString().contains("owner-only-note"));
    assertFalse(environments.toString().contains("owner-only-user"));
    assertFalse(environments.toString().contains("/owner-only/home"));
    assertFalse(environments.toString().contains("daemonToken"));
    assertFalse(environments.toString().contains("registrationToken"));
  }

  private static void assertSameStatus(JsonNode expected, JsonNode actual) {
    assertEquals(expected.get("status"), actual.get("status"));
    assertEquals(expiry(expected), expiry(actual));
  }

  private static Object expiry(JsonNode node) {
    JsonNode value = node.get("statusExpiresAt");
    return value == null || value.isNull() ? null : value.asLong();
  }

  @Test
  void agentDirectoryReturnsOwnedAndSharedActiveProjectionToSpaceMembers() throws Exception {
    String spaceId = createSpace(alice, "Agent directory space");
    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    UUID disabledOwnerId = accounts.create("chat-disabled", "password-123", StudioRole.USER).id();
    Cookie disabledOwner = cookie(accounts.login("chat-disabled", "password-123").token());
    mvc.perform(
            write(
                put(BASE + "/" + spaceId + "/members/" + disabledOwnerId),
                alice,
                "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    UUID disabledOwnerAgent = UUID.randomUUID();
    directoryAgent(disabledOwnerAgent, disabledOwnerId, "disabled-owner-agent", "disabled");
    mvc.perform(
            write(put(BASE + "/" + spaceId + "/agents/" + disabledOwnerAgent), disabledOwner, ""))
        .andExpect(status().isOk());
    jdbc.update(
        "update studio_user set disabled_at = current_timestamp where id = ?", disabledOwnerId);

    UUID aliceAgent = UUID.fromString("80000000-0000-0000-0000-000000000001");
    UUID bobAgent = UUID.fromString("00000000-0000-0000-0000-000000000002");
    UUID bobOwnedAgent = UUID.fromString("00000000-0000-0000-0000-000000000003");
    UUID archivedAgent = UUID.randomUUID();
    UUID privateAgent = UUID.randomUUID();
    directoryAgent(aliceAgent, aliceId, "same-name", "shared description");
    directoryAgent(bobAgent, bobId, "same-name", "bob description");
    directoryAgent(bobOwnedAgent, bobId, "z-private", "private bob description");
    directoryAgent(archivedAgent, aliceId, "archived-agent", "archived description");
    directoryAgent(privateAgent, aliceId, "private-agent", "private description");
    mvc.perform(write(put(BASE + "/" + spaceId + "/agents/" + aliceAgent), alice, ""))
        .andExpect(status().isOk());
    mvc.perform(write(put(BASE + "/" + spaceId + "/agents/" + bobAgent), bob, ""))
        .andExpect(status().isOk());
    mvc.perform(write(put(BASE + "/" + spaceId + "/agents/" + archivedAgent), alice, ""))
        .andExpect(status().isOk());
    // Leave the share edge in place to exercise the directory's own deleted filter.
    jdbc.update(
        "update agent set deleted_at = current_timestamp, default_model_id = null where id = ?",
        archivedAgent);

    JsonNode directory =
        json(
            mvc.perform(get(BASE + "/" + spaceId + "/agents").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    assertEquals(3, directory.size());
    assertDirectoryAgent(directory.get(0), bobAgent, bobId, true, "same-name", "bob description");
    assertDirectoryAgent(
        directory.get(1), aliceAgent, aliceId, true, "same-name", "shared description");
    assertDirectoryAgent(
        directory.get(2), bobOwnedAgent, bobId, false, "z-private", "private bob description");
    assertFalse(directory.toString().contains(archivedAgent.toString()));
    assertFalse(directory.toString().contains(disabledOwnerAgent.toString()));
    assertFalse(directory.toString().contains(privateAgent.toString()));
    mvc.perform(get(BASE + "/" + spaceId + "/agents").cookie(studioAdmin))
        .andExpect(status().isNotFound());
  }

  @Test
  void offlineEnvironmentCanBeDeletedDirectlyWithExpectedVersion() throws Exception {
    UUID environmentId = environment(aliceId, "lifecycle-env");
    String deletePath = "/api/platform/environments/" + environmentId;

    mvc.perform(
            delete(deletePath).cookie(alice).header("Origin", ORIGIN).param("expectedVersion", "1"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("version_conflict"));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from environment where id=?", Integer.class, environmentId));

    mvc.perform(
            delete(deletePath).cookie(alice).header("Origin", ORIGIN).param("expectedVersion", "0"))
        .andExpect(status().isNoContent());
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from environment where id=?", Integer.class, environmentId));
  }

  // Environment deletion waits for async schedule revocation before asserting database cleanup.
  @Test
  void environmentDeletePausesScheduleDeletesWorkSoftDeletesRowAndPreservesRunHistory()
      throws Exception {
    String spaceId = createSpace(alice, "Archive space");
    UUID environmentId = environment(aliceId, "archive-env");
    UUID agentId = agent(aliceId, "archive-agent");
    UUID scheduleId = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    jdbc.update(
        "insert into chat_space_schedule(id,space_id,title,message,enabled,trigger,time_zone,owner_user_id,version,request_hash,target_kind,agent_id,environment_id,cwd) "
            + "values (?,?,?,'message',true,'{\"type\":\"REPEAT\",\"frequency\":\"DAILY\",\"localDate\":null,\"time\":\"09:00\",\"weekday\":null,\"minute\":null,\"cron\":null,\"catchUpMinutes\":10}'::jsonb,'UTC',?,1,?,'NEW_SESSION',?,?,'/')",
        scheduleId,
        UUID.fromString(spaceId),
        "Archive schedule",
        aliceId,
        hash,
        agentId,
        environmentId);
    jdbc.update(
        "insert into durable_work(target_kind,target_id,available_at,wake_version,required_environment_id) values ('SCHEDULE',?,current_timestamp,1,?)",
        scheduleId,
        environmentId);
    jdbc.update(
        "insert into chat_space_schedule_run(id,schedule_id,actor_user_id,occurrence_key,scheduled_at,outcome) values (?,?,?,'history',current_timestamp,'SKIPPED')",
        runId,
        scheduleId,
        aliceId);

    mvc.perform(write(put(BASE + "/" + spaceId + "/environments/" + environmentId), alice, ""))
        .andExpect(status().isOk());
    String deleteEnv = "/api/platform/environments/" + environmentId;
    mvc.perform(
            delete(deleteEnv).cookie(alice).header("Origin", ORIGIN).param("expectedVersion", "1"))
        .andExpect(status().isConflict());
    assertTrue(
        jdbc.queryForObject(
            "select enabled from chat_space_schedule where id=?", Boolean.class, scheduleId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind='SCHEDULE' and target_id=?",
            Integer.class,
            scheduleId));
    mvc.perform(
            delete(deleteEnv).cookie(alice).header("Origin", ORIGIN).param("expectedVersion", "0"))
        .andExpect(status().isNoContent());
    awaitPostCommitEffect(
        () ->
            !jdbc.queryForObject(
                    "select enabled from chat_space_schedule where id=?", Boolean.class, scheduleId)
                && jdbc.queryForObject(
                        "select count(*) from durable_work where target_kind='SCHEDULE' and target_id=?",
                        Integer.class,
                        scheduleId)
                    == 0,
        "environment revocation should pause the schedule and delete its work");

    assertFalse(
        jdbc.queryForObject(
            "select enabled from chat_space_schedule where id=?", Boolean.class, scheduleId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind='SCHEDULE' and target_id=?",
            Integer.class,
            scheduleId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_schedule_run where id=? and schedule_id=?",
            Integer.class,
            runId,
            scheduleId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_environment where space_id=? and environment_id=?",
            Integer.class,
            UUID.fromString(spaceId),
            environmentId));
    assertTrue(
        jdbc.queryForObject(
            "select deleted_at is not null from environment where id=?",
            Boolean.class,
            environmentId));
    mvc.perform(get(deleteEnv).cookie(alice)).andExpect(status().isNotFound());

    // The paused schedule still references the agent; deleting soft-deletes it and releases the
    // name.
    jdbc.queryForObject("select name from agent where id=?", String.class, agentId);
    mvc.perform(
            delete("/api/platform/agents/" + agentId)
                .cookie(alice)
                .header("Origin", ORIGIN)
                .param("expectedVersion", "0"))
        .andExpect(status().isNoContent());
    assertTrue(
        jdbc.queryForObject(
            "select deleted_at is not null from agent where id=?", Boolean.class, agentId));
  }

  @Test
  void disablingAndReenablingAnAccountPreservesItsScheduleAlarmAndHistory() throws Exception {
    String spaceId = createSpace(alice, "Disable space");
    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());
    UUID environmentId = environment(aliceId, "disable-env");
    UUID agentId = agent(aliceId, "disable-agent");
    UUID scheduleId = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String hash = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
    jdbc.update(
        "insert into chat_space_schedule(id,space_id,title,message,enabled,trigger,time_zone,owner_user_id,version,request_hash,target_kind,agent_id,environment_id,cwd) "
            + "values (?,?,?,'message',true,'{\"type\":\"REPEAT\",\"frequency\":\"DAILY\",\"localDate\":null,\"time\":\"09:00\",\"weekday\":null,\"minute\":null,\"cron\":null,\"catchUpMinutes\":10}'::jsonb,'UTC',?,1,?,'NEW_SESSION',?,?,'/')",
        scheduleId,
        UUID.fromString(spaceId),
        "Disable schedule",
        aliceId,
        hash,
        agentId,
        environmentId);
    jdbc.update(
        "insert into durable_work(target_kind,target_id,available_at,wake_version) values ('SCHEDULE',?,current_timestamp + interval '1 day',7)",
        scheduleId);
    String alarmSql =
        "select available_at,wake_version from durable_work where target_kind='SCHEDULE' and target_id=?";
    var alarm = jdbc.queryForMap(alarmSql, scheduleId);
    jdbc.update(
        "insert into chat_space_schedule_run(id,schedule_id,actor_user_id,occurrence_key,scheduled_at,outcome) values (?,?,?,'history',current_timestamp,'SKIPPED')",
        runId,
        scheduleId,
        aliceId);

    accounts.update(aliceId, null, null, null, false);

    // Dispatch checks account eligibility when the alarm fires. Account changes leave it intact.
    assertTrue(
        jdbc.queryForObject(
            "select enabled from chat_space_schedule where id=?", Boolean.class, scheduleId));
    assertEquals(alarm, jdbc.queryForMap(alarmSql, scheduleId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_schedule_run where id=? and schedule_id=?",
            Integer.class,
            runId,
            scheduleId));
    JsonNode directory =
        json(
            mvc.perform(get(BASE + "/" + spaceId + "/user-directory").cookie(bob))
                .andExpect(status().isOk())
                .andReturn());
    assertTrue(directory.toString().contains("chat-bob"));
    assertFalse(directory.toString().contains("chat-alice"));

    accounts.update(aliceId, null, null, null, true);
    assertTrue(
        jdbc.queryForObject(
            "select enabled from chat_space_schedule where id=?", Boolean.class, scheduleId));
    assertEquals(alarm, jdbc.queryForMap(alarmSql, scheduleId));
  }

  @Test
  void disabledMemberKeepsUsernameInMembersListAndRejectsRoleChangesButAllowsRemoval()
      throws Exception {
    String spaceId = createSpace(alice, "Disabled member space");
    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), alice, "{\"role\":\"MEMBER\"}"))
        .andExpect(status().isOk());

    accounts.update(bobId, null, null, null, false);

    JsonNode members =
        json(
            mvc.perform(get(BASE + "/" + spaceId + "/members").cookie(alice))
                .andExpect(status().isOk())
                .andReturn());
    String bobUsername = null;
    for (JsonNode entry : members) {
      if (bobId.toString().equals(entry.path("userId").asText())) {
        bobUsername = entry.path("username").asText(null);
      }
    }
    assertEquals("chat-bob", bobUsername);

    mvc.perform(
            write(put(BASE + "/" + spaceId + "/members/" + bobId), alice, "{\"role\":\"OWNER\"}"))
        .andExpect(status().isNotFound());

    mvc.perform(
            delete(BASE + "/" + spaceId + "/members/" + bobId)
                .cookie(alice)
                .header("Origin", ORIGIN))
        .andExpect(status().isOk());
  }

  @Test
  void forkEndpointRejectsNonCanonicalIdempotencyKeyHeader() throws Exception {
    String spaceId = createSpace(alice, "Fork header space");
    String uppercaseKey = UUID.randomUUID().toString().toUpperCase();
    String id = UUID.randomUUID().toString();
    String body =
        """
        {"sourceSessionId":"%s","sourceThreadId":"%s","turnEndEntryId":"%s","title":"Fork","environmentId":"%s","cwd":"/tmp"}
        """
            .formatted(id, id, id, id);
    mvc.perform(
            write(post(BASE + "/" + spaceId + "/forks"), alice, body)
                .header("Idempotency-Key", uppercaseKey))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.reason").value("INVALID_ARGUMENT"));
  }

  private String createSpace(Cookie user, String title) throws Exception {
    return json(mvc.perform(write(post(BASE), user, "{\"title\":\"" + title + "\"}"))
            .andExpect(status().isOk())
            .andReturn())
        .get("id")
        .asText();
  }

  private UUID environment(UUID owner, String name) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        """
        insert into environment(id,owner_user_id,name,config)
        values (?,?,?,'{}'::jsonb)
        """,
        id,
        owner,
        name + "-" + id.toString().substring(0, 8));
    return id;
  }

  private void environmentConnection(UUID environmentId, Instant lastSeenAt, Instant leaseUntil) {
    String metadata =
        new DaemonReadyMetadataCodec()
            .encode(
                new DaemonReadyMetadata(
                    "2.0.0",
                    new DaemonHostInfo(
                        DaemonOperatingSystem.LINUX,
                        "UTC",
                        "tester",
                        "/fixture/home",
                        "/tmp",
                        "amd64")));
    jdbc.update(
        """
        insert into environment_connection (
            environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
            daemon_public_key, status, ready_metadata, last_seen_at, lease_until
        ) values (?, ?, ?, ?, ?, decode(repeat('00', 32), 'hex'), 'READY', ?::jsonb, ?, ?)
        """,
        environmentId,
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        metadata,
        Timestamp.from(lastSeenAt),
        Timestamp.from(leaseUntil));
  }

  private static JsonNode environmentById(JsonNode environments, UUID environmentId) {
    for (JsonNode environment : environments) {
      if (environmentId.toString().equals(environment.path("id").asText())) {
        return environment;
      }
    }
    throw new AssertionError("environment not found: " + environmentId);
  }

  private static void assertDirectoryAgent(
      JsonNode projection,
      UUID id,
      UUID ownerId,
      boolean sharedInSpace,
      String name,
      String description) {
    assertEquals(10, projection.size());
    assertEquals(id.toString(), projection.get("id").asText());
    assertEquals(ownerId.toString(), projection.get("ownerId").asText());
    assertEquals(sharedInSpace, projection.get("sharedInSpace").asBoolean());
    assertEquals(name, projection.get("name").asText());
    assertEquals(description, projection.get("description").asText());
    assertEquals("local", projection.get("driver").asText());
    assertEquals(id.toString(), projection.get("environmentId").asText());
    assertEquals("directory-" + id, projection.get("environmentName").asText());
    assertFalse(projection.get("environmentReady").asBoolean());
    assertEquals("claude", projection.get("runtime").asText());
    assertFalse(projection.has("config"));
  }

  private void directoryAgent(UUID id, UUID owner, String name, String description) {
    jdbc.update(
        "insert into environment(id,owner_user_id,name,config) values(?,?,?,'{}'::jsonb)",
        id,
        owner,
        "directory-" + id);
    jdbc.update(
        "insert into agent(id,owner_user_id,name,description,driver,environment_id,runtime) values (?,?,?,?,'local',?,'claude')",
        id,
        owner,
        name,
        description,
        id);
  }

  private UUID agent(UUID owner, String name) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into agent(id,owner_user_id,name,driver,environment_id,runtime) values (?,?,?,'local',?,'claude')",
        id,
        owner,
        name + "-" + id.toString().substring(0, 8),
        environment(owner, "agent-env-" + id));
    return id;
  }

  private MockHttpServletRequestBuilder write(
      MockHttpServletRequestBuilder request, Cookie user, String body) {
    return request
        .cookie(user)
        .header("Origin", ORIGIN)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body);
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private static Cookie cookie(String token) {
    return new Cookie("studio_session", token);
  }
}
