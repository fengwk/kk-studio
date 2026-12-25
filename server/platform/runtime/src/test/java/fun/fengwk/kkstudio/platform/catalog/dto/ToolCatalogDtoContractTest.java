package fun.fengwk.kkstudio.platform.catalog.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Tool catalog 的 wire 契约：name 与 description 为字符串，provider 是嵌套对象。 */
class ToolCatalogDtoContractTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  @Test
  void toolCatalogEntrySerializesIdentityAndProvider() {
    ToolCatalogEntryDTO dto = new ToolCatalogEntryDTO();
    dto.setName("read");
    dto.setDescription("Read a file.");
    dto.setProvider(new ToolProviderDTO(ToolProviderKind.BUILTIN, "builtin", "Built-in"));

    assertEquals(
        MAPPER.readTree(
            """
            {
              "name": "read",
              "description": "Read a file.",
              "provider": {"kind": "BUILTIN", "id": "builtin", "name": "Built-in"}
            }
            """),
        MAPPER.valueToTree(dto));
  }
}
