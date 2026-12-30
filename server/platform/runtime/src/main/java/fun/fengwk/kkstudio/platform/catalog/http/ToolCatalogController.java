package fun.fengwk.kkstudio.platform.catalog.http;

import lombok.AllArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolCatalogQueryService;

import java.util.List;

/** 当前用户可选的 Builtin Agent 工具。 */
@AllArgsConstructor
@RequestMapping("/api/platform/tools")
@RestController
public class ToolCatalogController {

  private final ToolCatalogQueryService toolCatalogQueryService;

  @GetMapping
  public List<ToolCatalogEntryDTO> listTools(StudioPrincipal principal) {
    return toolCatalogQueryService.listTools(principal.userId());
  }
}
