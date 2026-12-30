package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupMember;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class ConfigSyncSnapshotPostgresTest extends PostgresSchemaSupport {
  @Test
  void readsOrderedGroupsWithoutPerGroupQueries() throws Exception {
    try (Connection c = newConnection();
        Statement st = c.createStatement()) {
      resetDatabase(c);
      applyBaseline(c);
      st.execute(
          """
          insert into user_account(id,username,password_hash,role) values (1,'alice','test','USER'),(2,'bob','test','USER');
          insert into provider(id,owner_user_id,name,kind) select id,id,'p','openai' from user_account;
          insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config)
          select u.id*1000+i,u.id,'m'||i,'MODEL',u.id,'up','{}' from user_account u cross join generate_series(1,128) i;
          """);
      c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      c.setAutoCommit(false);
      JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(c, true));
      AtomicInteger queries = new AtomicInteger();
      ModelRepository repository =
          new ModelRepository(
              sql -> {
                queries.incrementAndGet();
                return jdbc.sql(sql);
              });
      var reader =
          new ConfigSyncSnapshotReader(
              mock(ProviderRepository.class),
              repository,
              mock(AgentRepository.class),
              mock(EnvironmentRepository.class),
              mock(PluginConfigurationRepository.class),
              ConfigSyncFixtures.registry(),
              mock(McpServerService.class),
              mock(SkillPackageService.class));
      // 每个用户目录大小固定，比较不同组数下的模型查询成本，不绑定具体 SQL 条数。
      int small = 0;
      for (int groups : List.of(2, 100)) {
        st.execute(
            "update model set kind='GROUP',provider_id=null,upstream_model_id=null where id%1000>"
                + (128 - groups));
        st.execute(
            """
            insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)
            select id,pos,owner_user_id,owner_user_id*1000+1,v||id from model cross join (values(1,'a'),(0,'z')) x(pos,v)
            where kind='GROUP' and id%1000<>128 on conflict do nothing
            """);
        queries.set(0);
        List<Model> models = reader.read(1L).models();
        assertEquals(128, models.size());
        for (Model model : models) {
          assertEquals(1L, model.ownerUserId());
          assertEquals(
              model.id() > 1128 - groups && model.id() != 1128
                  ? List.of(
                      new ModelGroupMember(1001L, "m1", "z" + model.id()),
                      new ModelGroupMember(1001L, "m1", "a" + model.id()))
                  : List.of(),
              model.groupMembers());
        }
        if (groups == 2) {
          small = queries.get();
        }
      }
      assertEquals(small, queries.get());
      var members = repository.listAllGroupMembers(1L);
      assertEquals(99, members.size());
      assertEquals(repository.listGroupMembers(1L, 1127L), members.get(1127L));
    }
  }
}
