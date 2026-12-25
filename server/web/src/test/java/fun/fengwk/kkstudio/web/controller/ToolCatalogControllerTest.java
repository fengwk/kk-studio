package fun.fengwk.kkstudio.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 离线可选的运行时 tool 目录 HTTP 契约。 */
@AutoConfigureMockMvc
class ToolCatalogControllerTest extends WebPostgresTestSupport {

  @Autowired private MockMvc mockMvc;
  @Autowired private JsonMapper jsonMapper;

  @Test
  void exposesExactNameAndDescriptionFieldsInFixedOrder() throws Exception {
    // 工具目录返回固定内置可选工具集合与顺序；每项精确只有 name 与 description。
    MvcResult result =
        mockMvc
            .perform(get("/api/platform/tools"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.name == 'job_list')]").doesNotExist())
            .andReturn();

    JsonNode root = jsonMapper.readTree(result.getResponse().getContentAsString());
    assertTrue(root.isArray());
    List<String> names = new ArrayList<>();
    for (JsonNode entry : root) {
      assertEquals(Set.of("name", "description"), Set.copyOf(entry.propertyNames()));
      assertTrue(!entry.path("description").asText().isBlank());
      assertTrue(!entry.path("name").asText().startsWith("mavis_"));
      names.add(entry.path("name").asText());
    }
    assertEquals(
        List.of(
            "ask_user",
            "edit",
            "lsp_goto_definition",
            "lsp_java_decompile",
            "lsp_workspace_symbols",
            "shell",
            "find",
            "grep",
            "read",
            "task",
            "write"),
        names);
  }
}
