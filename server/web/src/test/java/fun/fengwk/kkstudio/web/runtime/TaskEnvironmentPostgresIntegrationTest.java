package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 从真实目录、冻结参数、会话 placement 到实际 Turn capabilities 的环境过滤。 */
@Import(TaskEnvironmentPostgresIntegrationTest.HostConfiguration.class)
class TaskEnvironmentPostgresIntegrationTest extends WebPostgresTestSupport {
  @Autowired private AgentService agents;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private EnvironmentHostQueries hostQueries;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor processor;

  static class HostConfiguration {
    @Bean
    @Primary
    EnvironmentHostQueries hostQueries() {
      return mock(EnvironmentHostQueries.class);
    }
  }

  @Test
  void sessionPlacementFiltersFrozenLocalSubagentsBeforeModelPlanning() {
    UUID owner =
        jdbc.queryForObject(
            "select owner_user_id from agent where id=md5('kkstudio:agent:default-assistant')::uuid",
            UUID.class);
    UUID a = environment(owner, "A");
    UUID b = environment(owner, "B");
    var localA = agents.createAgent(owner, local("local-a", a));
    var localB = agents.createAgent(owner, local("local-b", b));
    var cloud = agents.createAgent(owner, builtin(owner, "cloud", List.of()));
    var parentConfig =
        builtin(owner, "coordinator", List.of(localA.getId(), localB.getId(), cloud.getId()));
    parentConfig.setTools(List.of("task"));
    var parent = agents.createAgent(owner, parentConfig);
    when(hostQueries.ready(any()))
        .thenAnswer(call -> Optional.of(new HostStamp(call.getArgument(0), new UUID(0, 1))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    var space = chatSpaces.create(owner, "environment filter");
    UUID thread =
        sessionCreation
            .create(
                owner,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "Environment filter",
                    null,
                    a,
                    "/workspace",
                    parent.getId(),
                    List.of(new HarnessUserMessageContentDTO.TextDTO("plan only"))))
            .threadId();
    var claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    assertEquals(thread, claim.target().id());
    assertEquals(ThreadProcessResult.COMPLETED, processor.process(claim));
    var start =
        runtime.getThreadHistory(thread).path().entries().stream()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals(
        Set.of(localA.getName(), cloud.getName()),
        start.capabilities().subagentBindings().stream()
            .map(binding -> binding.name())
            .collect(Collectors.toSet()));
    var frozen =
        HarnessJson.STRICT
            .readTree(start.identity().agent().effectiveParameters())
            .path("subagents");
    assertEquals(3, frozen.size());
    var environments = new HashMap<String, String>();
    frozen.forEach(
        node ->
            environments.put(
                node.path("name").asText(),
                node.path("environmentId").isNull() ? null : node.path("environmentId").asText()));
    assertEquals(a.toString(), environments.get(localA.getName()));
    assertEquals(b.toString(), environments.get(localB.getName()));
    assertTrue(environments.containsKey(cloud.getName()));
    assertNull(environments.get(cloud.getName()));
  }

  private UUID environment(UUID owner, String name) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,registration_token_hash,config) values (?,?,?,?,'{}'::jsonb)",
        id,
        owner,
        name,
        id.toString().replace("-", "").repeat(2));
    return id;
  }

  private AgentCreateDTO local(String name, UUID environment) {
    var dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("local");
    dto.setRuntime("claude");
    dto.setEnvironmentId(environment);
    return dto;
  }

  private AgentCreateDTO builtin(UUID owner, String name, List<UUID> children) {
    var dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("builtin");
    dto.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where name='acceptance-stub' and owner_user_id=?",
            UUID.class,
            owner));
    dto.setVariant("default");
    dto.setSubagentIds(children);
    return dto;
  }
}
