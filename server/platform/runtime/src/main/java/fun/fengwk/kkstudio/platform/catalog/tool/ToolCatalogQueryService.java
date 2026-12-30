package fun.fengwk.kkstudio.platform.catalog.tool;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** Lists Builtin Agent choices: fixed tools followed by the actor's available Direct tools. */
@Service
public class ToolCatalogQueryService {

  private final HarnessCatalog harnessCatalog;
  private final DirectPluginToolCatalog directTools;

  public ToolCatalogQueryService(
      HarnessCatalog harnessCatalog, DirectPluginToolCatalog directTools) {
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    this.directTools = Objects.requireNonNull(directTools, "directTools");
  }

  public List<ToolCatalogEntryDTO> listTools(Long actor) {
    return Stream.concat(
            harnessCatalog.selectableTools().stream().map(tool -> tool.definition().descriptor()),
            directTools.list(actor).tools().values().stream()
                .map(entry -> entry.binding().descriptor()))
        .map(ToolCatalogQueryService::toDto)
        .toList();
  }

  private static ToolCatalogEntryDTO toDto(ToolDescriptor descriptor) {
    ToolCatalogEntryDTO dto = new ToolCatalogEntryDTO();
    dto.setName(descriptor.name());
    dto.setDescription(descriptor.description());
    return dto;
  }
}
