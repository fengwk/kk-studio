package fun.fengwk.kkstudio.platform.catalog.dto;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Tool catalog 的 wire 契约：精确为 name 与 description 两个字符串字段。 */
class ToolCatalogDtoContractTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  @Test
  void toolCatalogEntrySerializesOnlyNameAndDescription() {
    ToolCatalogEntryDTO dto = new ToolCatalogEntryDTO();
    dto.setName("read");
    dto.setDescription("Read a file.");

    assertEquals(
        MAPPER.readTree("{\"name\":\"read\",\"description\":\"Read a file.\"}"),
        MAPPER.valueToTree(dto));
  }
}
