package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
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
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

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
    SkillRelay testSkillRelay() {
      return mock(SkillRelay.class);
    }

    @Bean
    @Primary
    EnvironmentHostQueries hostQueries() {
      return mock(EnvironmentHostQueries.class);
    }
  }

  @Test
  void sessionPlacementFiltersFrozenLocalSubagentsBeforeModelPlanning() {
    Long owner = jdbc.queryForObject("select owner_user_id from agent where id=2", Long.class);
    Long a = environment(owner, "A");
    Long b = environment(owner, "B");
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
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    var space = chatSpaces.create(owner, "environment filter");
    Long thread =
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
                    WorkspaceMode.EXISTING,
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
    var system =
        runtime.getThreadHistory(thread).path().entries().stream()
            .map(Entry::payload)
            .filter(SystemPayload.class::isInstance)
            .map(SystemPayload.class::cast)
            .filter(payload -> payload.sections().containsKey("5-subagents"))
            .findFirst()
            .orElseThrow();
    var subagents = system.sections().get("5-subagents");
    assertTrue(subagents.contains(localA.getName()));
    assertTrue(subagents.contains(cloud.getName()));
    assertFalse(subagents.contains(localB.getName()));
  }

  private Long environment(Long owner, String name) {
    Long id = nextId();
    jdbc.update(
        "insert into environment(id,owner_user_id,name,registration_token_hash,config) values (?,?,?,?,'{}'::jsonb)",
        id,
        owner,
        name,
        "%064x".formatted(id));
    return id;
  }

  private AgentCreateDTO local(String name, Long environment) {
    var dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("local");
    dto.setRuntime("claude");
    dto.setEnvironmentId(environment);
    return dto;
  }

  private AgentCreateDTO builtin(Long owner, String name, List<Long> children) {
    var dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("builtin");
    dto.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where name='acceptance-stub' and owner_user_id=?",
            Long.class,
            owner));
    dto.setVariant("default");
    dto.setSubagentIds(children);
    return dto;
  }
}
