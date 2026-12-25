package fun.fengwk.kkstudio.platform.catalog.tool;

import org.springframework.stereotype.Service;

import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO;

import java.util.List;
import java.util.Objects;

/** 固定工具目录的 Platform 查询边界，提供全部可选择工具的列表。 */
@Service
public class ToolCatalogQueryService {

  private final HarnessCatalog harnessCatalog;

  public ToolCatalogQueryService(HarnessCatalog harnessCatalog) {
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
  }

  public List<ToolCatalogEntryDTO> listTools() {
    return harnessCatalog.selectableTools().stream().map(ToolCatalogQueryService::toDto).toList();
  }

  private static ToolCatalogEntryDTO toDto(ToolContribution contribution) {
    ToolDescriptor descriptor = contribution.definition().descriptor();
    ToolCatalogEntryDTO dto = new ToolCatalogEntryDTO();
    dto.setName(descriptor.name());
    dto.setDescription(descriptor.description());
    return dto;
  }
}
