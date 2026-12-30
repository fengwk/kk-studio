package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.plugin.*;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginManagementService;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Import(CliApprovalHttpIntegrationTest.Probe.class)
class CliApprovalHttpIntegrationTest extends WebPostgresTestSupport {
  @Autowired WebApplicationContext context;
  @Autowired StudioAccountFilter filter;
  @Autowired StudioAccountService accounts;
  @Autowired AgentShareService agents;
  @Autowired List<ExecutionOperations.Operation> handlers;
  @Autowired JdbcClient jdbc;
  @Autowired ObjectMapper json;
  @Autowired PluginManagementService plugins;
  @Autowired HarnessStore store;
  private ExecutionOperations operations;

  private ExecutionResult call(String op, String... args) {
    return operations.handle(
        EnvironmentId.of(7L),
        ExecutionCall.newBuilder()
            .setExecution(
                ExecutionIdentity.newBuilder().setExecutionId(9L).setControlId(11L).setCwd("/work"))
            .setOperation(op)
            .addAllArgs(List.of(args))
            .build());
  }

  @Test
  void onlyLoggedInInitiatorCanApproveAndOnlyCurrentGrantsCanConsume() throws Exception {
    var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    String password = WebAccountTestFixture.ADMIN_PASSWORD;
    accounts.create("cli-user", password, StudioRole.USER);
    var user = accounts.login("cli-user", password);
    var owner = user.user().id();
    var admin = accounts.login(WebAccountTestFixture.ADMIN_USERNAME, password);
    var own = new Cookie(StudioBrowserSession.COOKIE, user.token());
    var other = new Cookie(StudioBrowserSession.COOKIE, admin.token());
    jdbc.sql("insert into environment(id,owner_user_id,name,config) values (7,?,'Host','{}')")
        .param(owner)
        .update();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,runtime,environment_id) values (8,?,'cli','local','codex',7)")
        .param(owner)
        .update();
    var execution = new Execution(11L, owner, 3L, 4L, 5L, 6L, 7L, "/work", 8L);
    operations =
        new ExecutionOperations(
            agents, id -> store.readSnapshot(tx -> Optional.of(execution)), handlers);
    String share = "user.environment.share";
    String recipient = admin.user().id().toString();
    String help = call("cli.capabilities").getResultJson();
    assertTrue(help.contains("user.environment.list"));
    assertFalse(help.contains(share));
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        call(share, "7", "--user", recipient).getErrorCode());
    assertEquals(
        ExecutionErrorCode.EXECUTION_FORBIDDEN,
        call("user.plugin.enable", "cli-probe", "--expect-version", "1").getErrorCode());
    jdbc.sql("update agent set cli_permissions='{SHARE}' where id=8").update();
    var preview = json.readTree(call(share, "7", "--user", recipient).getResultJson());
    assertTrue(preview.required("confirmationRequired").asBoolean());
    assertFalse(preview.has("confirmation"));
    String path = "/api/me/cli-confirmations/" + preview.required("requestId").asString();
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
    mvc.perform(get(path).cookie(other)).andExpect(status().isNotFound());
    mvc.perform(get(path).cookie(own)).andExpect(status().isOk());
    var approve =
        post(path)
            .header("Origin", "http://localhost")
            .contentType("application/json")
            .content("{\"name\":\"Host\"}");
    mvc.perform(approve.cookie(other)).andExpect(status().isNotFound());
    var request =
        post(path)
            .header("Origin", "http://localhost")
            .contentType("application/json")
            .content("{\"name\":\"Host\"}")
            .cookie(own);
    var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
    String token = json.readTree(response.getContentAsString()).required("confirmation").asString();
    mvc.perform(request).andExpect(status().isNotFound());
    String[] args = {"7", "--user", recipient, "--confirmation", token};
    jdbc.sql("update agent set cli_permissions='{}' where id=8").update();
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, call(share, args).getErrorCode());
    assertEquals("{\"operations\":[]}", call("cli.capabilities").getResultJson());
    jdbc.sql("update agent set cli_permissions='{SHARE,MANAGE_RESOURCE}' where id=8").update();
    jdbc.sql("update environment set name='Renamed' where id=7").update();
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, call(share, args).getErrorCode());
    jdbc.sql("update environment set name='Host',version=1 where id=7").update();
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, call(share, args).getErrorCode());
    jdbc.sql("update environment set version=0 where id=7").update();
    assertTrue(call(share, args).getResultJson().contains("shared"));
    assertEquals(1, jdbc.sql("delete from environment_share where environment_id=7").update());
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, call(share, args).getErrorCode());
    for (boolean enabled : List.of(true, false)) {
      var version = plugins.getPlugin(owner, "cli-probe").getConfiguration().getVersion();
      assertTrue(
          call(
                  enabled ? "user.plugin.enable" : "user.plugin.disable",
                  "cli-probe",
                  "--expect-version",
                  Long.toString(version))
              .hasResultJson());
      var config = plugins.getPlugin(owner, "cli-probe").getConfiguration();
      assertEquals(version + 1, config.getVersion());
      assertEquals(enabled, json.readTree(config.getValuesJson()).required("enabled").asBoolean());
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Probe {
    @Bean
    Plugin cliProbe() {
      return new Plugin() {
        public PluginDescriptor descriptor() {
          return new PluginDescriptor("cli-probe", "CLI Probe", "1.0.0");
        }

        public PluginConfigSchema configurationSchema() {
          return new PluginConfigSchema(
              new InputSchema(null, Map.of("enabled", new BooleanSchema(null)), Set.of(), false),
              "{\"enabled\":false}",
              Map.of());
        }

        public PluginAuthSpec authenticationSpec() {
          return new PluginAuthSpec.None();
        }

        public PluginInstance configure(PluginConfig config, PluginContext context) {
          return new PluginInstance() {
            public List<PluginCapability> capabilities() {
              return List.of();
            }

            public void close() {}
          };
        }
      };
    }
  }
}
