package fun.fengwk.kkstudio.platform.environment;

import org.springframework.beans.BeanUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.DaemonMcpServerConfiguration;
import fun.fengwk.kkstudio.platform.environment.dto.McpSecretUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerConfigDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerUpdateDTO;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class McpServerService {
  private static final String RESOURCE = "mcpServer";
  private static final String SELECT =
      "select id,name,config::text,version from mcp_server where owner_user_id=? ";
  private final JdbcClient jdbc;
  private final IdGenerator ids;
  private final EnvironmentRepository environments;

  public McpServerService(JdbcClient jdbc, IdGenerator ids, EnvironmentRepository environments) {
    this.jdbc = jdbc;
    this.ids = ids;
    this.environments = environments;
  }

  private record Server(long id, String name, DaemonMcpServerConfiguration config, long version) {
    McpServerDTO dto() {
      return view(id, name, config, version);
    }
  }

  private List<Server> select(Long owner, Long id, boolean lock) {
    var query =
        jdbc.sql(
                SELECT
                    + (id == null ? "order by updated_at desc,id" : "and id=?")
                    + (lock ? " for update" : ""))
            .param(owner);
    if (id != null) {
      query.param(id);
    }
    return query
        .query(
            (rs, n) ->
                new Server(
                    rs.getLong(1),
                    rs.getString(2),
                    DaemonConfigCodec.readServer(rs.getString(2), rs.getString(3)),
                    rs.getLong(4)))
        .list();
  }

  public List<McpServerDTO> list(Long owner) {
    return select(owner, null, false).stream().map(Server::dto).toList();
  }

  public McpServerDTO get(Long owner, long id) {
    return require(owner, id, false).dto();
  }

  private Server require(Long owner, long id, boolean lock) {
    return select(owner, id, lock).stream()
        .findFirst()
        .orElseThrow(() -> DomainException.notFound(RESOURCE));
  }

  private Server lock(Long owner, long id, Long expected) {
    if (expected == null) {
      throw DomainException.validation(RESOURCE, "expectedVersion required");
    }
    var current = require(owner, id, true);
    if (current.version() != expected) {
      throw DomainException.versionConflict(RESOURCE, expected, current.version());
    }
    return current;
  }

  @Transactional
  public McpServerDTO create(Long owner, McpServerCreateDTO request) {
    var config = configure(request.name(), request.config(), request.secretPatch(), null);
    long id = ids.nextId();
    try {
      jdbc.sql("insert into mcp_server(id,owner_user_id,name,config) values (?,?,?,?::jsonb)")
          .params(id, owner, request.name(), DaemonConfigCodec.writeServer(request.name(), config))
          .update();
    } catch (DuplicateKeyException duplicate) {
      throw DomainException.duplicate(RESOURCE, "MCP server name already exists", duplicate);
    }
    return get(owner, id);
  }

  @Transactional
  public McpServerDTO update(Long owner, long id, McpServerUpdateDTO request) {
    var current = lock(owner, id, request.expectedVersion());
    var config =
        configure(request.name(), request.config(), request.secretPatch(), current.config());
    try {
      jdbc.sql(
              "update mcp_server set name=?,config=?::jsonb,version=version+1,updated_at=greatest(updated_at,current_timestamp) where owner_user_id=? and id=?")
          .params(request.name(), DaemonConfigCodec.writeServer(request.name(), config), owner, id)
          .update();
    } catch (DuplicateKeyException duplicate) {
      throw DomainException.duplicate(RESOURCE, "MCP server name already exists", duplicate);
    }
    environments.refreshMcp(owner, id);
    return get(owner, id);
  }

  @Transactional
  public void delete(Long owner, long id, long expectedVersion) {
    lock(owner, id, expectedVersion);
    if (jdbc.sql("select exists(select 1 from environment_mcp_server where mcp_server_id=?)")
        .param(id)
        .query(Boolean.class)
        .single()) {
      throw DomainException.conflict(
          "MCP_SERVER_IN_USE", "Remove the server from environments first");
    }
    jdbc.sql("delete from mcp_server where owner_user_id=? and id=?").params(owner, id).update();
  }

  public static McpServerConfigDTO validateDefinition(String name, McpServerConfigDTO definition) {
    return publicConfig(configure(name, definition, null, null));
  }

  static DaemonMcpServerConfiguration configure(
      String name,
      McpServerConfigDTO definition,
      McpSecretUpdateDTO patch,
      DaemonMcpServerConfiguration previous) {
    if (name == null || definition == null) {
      throw DomainException.validation(RESOURCE, "name and config required");
    }
    var server = new DaemonMcpServerConfiguration();
    BeanUtils.copyProperties(definition, server);
    var input = new DaemonConfigDTO();
    input.setMcpServers(Map.of(name, server));
    DaemonConfigDTO current = null;
    if (previous != null) {
      current = new DaemonConfigDTO();
      current.setMcpServers(Map.of(name, previous));
    }
    try {
      var merged =
          DaemonConfigCodec.applySecretUpdates(
              input, current, patch == null ? Map.of() : Map.of(name, patch));
      return DaemonConfigCodec.validate(merged).getMcpServers().get(name);
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation(RESOURCE, invalid.getMessage());
    }
  }

  private static McpServerConfigDTO publicConfig(DaemonMcpServerConfiguration server) {
    var result = new McpServerConfigDTO();
    BeanUtils.copyProperties(server, result);
    return result;
  }

  static McpServerDTO view(
      long id, String name, DaemonMcpServerConfiguration server, long version) {
    var config = publicConfig(server);
    Map<String, Boolean> status = new LinkedHashMap<>();
    if (server.getEnv() != null) {
      server.getEnv().keySet().forEach(key -> status.put("env." + key, true));
    }
    if (server.getHeaders() != null) {
      server.getHeaders().keySet().forEach(key -> status.put("headers." + key, true));
    }
    return new McpServerDTO(Long.toString(id), name, config, status, version);
  }
}
