package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;

/** 可离线选择的工具 catalog 条目。 */
@Data
public class ToolCatalogEntryDTO {

  /** 模型可见工具名：以字母开头，仅包含字母、数字、{@code _} 或 {@code -}；全局唯一。 */
  private String name;

  /** 工具描述（非空白）。 */
  private String description;

  /** 工具提供者；目录条目必然来自某个 provider。 */
  private ToolProviderDTO provider;
}
