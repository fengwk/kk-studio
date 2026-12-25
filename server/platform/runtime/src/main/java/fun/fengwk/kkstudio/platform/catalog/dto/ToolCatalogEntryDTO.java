package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;

/** 只读工具目录条目。 */
@Data
public class ToolCatalogEntryDTO {

  /** 模型可见工具名：以字母开头，仅包含字母、数字、{@code _} 或 {@code -}；全局唯一。 */
  private String name;

  /** 工具描述（非空白）。 */
  private String description;
}
