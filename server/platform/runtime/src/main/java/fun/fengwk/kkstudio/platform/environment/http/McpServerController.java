package fun.fengwk.kkstudio.platform.environment.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerCreateDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerDTO;
import fun.fengwk.kkstudio.platform.environment.dto.McpServerUpdateDTO;

import java.util.List;

@RestController
public class McpServerController {
  private final McpServerService service;

  public McpServerController(McpServerService service) {
    this.service = service;
  }

  @GetMapping("/api/platform/mcp-servers")
  public List<McpServerDTO> listMcpServers(StudioPrincipal principal) {
    return service.list(principal.userId());
  }

  @GetMapping("/api/platform/mcp-servers/{mcpServerId}")
  public McpServerDTO getMcpServer(@PathVariable String mcpServerId, StudioPrincipal principal) {
    return service.get(principal.userId(), parse(mcpServerId));
  }

  @PostMapping("/api/platform/mcp-servers")
  @ResponseStatus(HttpStatus.CREATED)
  public McpServerDTO createMcpServer(
      @RequestBody McpServerCreateDTO request, StudioPrincipal principal) {
    return service.create(principal.userId(), request);
  }

  @PutMapping("/api/platform/mcp-servers/{mcpServerId}")
  public McpServerDTO updateMcpServer(
      @PathVariable String mcpServerId,
      @RequestBody McpServerUpdateDTO request,
      StudioPrincipal principal) {
    return service.update(principal.userId(), parse(mcpServerId), request);
  }

  @DeleteMapping("/api/platform/mcp-servers/{mcpServerId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteMcpServer(
      @PathVariable String mcpServerId,
      @RequestParam long expectedVersion,
      StudioPrincipal principal) {
    service.delete(principal.userId(), parse(mcpServerId), expectedVersion);
  }

  private static long parse(String value) {
    try {
      return DecimalLongs.parsePositive(value, "mcpServerId");
    } catch (IllegalArgumentException invalid) {
      throw DomainException.validation("mcpServerId", "A positive decimal ID is required");
    }
  }
}
