package fun.fengwk.kkstudio.studio.workbench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.util.List;
import java.util.UUID;

class TabInputTest {
  private final JsonMapper json = JsonMapper.builder().build();

  private ObjectNode tree(int size) {
    var result = json.createObjectNode();
    var bindings = result.putObject("bindings");
    var node = result.putObject("layout");
    for (int i = 1; i <= size; i++) {
      String pane = new UUID(1, i).toString();
      bindings
          .putObject(pane)
          .put("kind", "vscode")
          .put("environmentId", "123")
          .put("directory", "/src");
      if (i == size) {
        node.put("paneId", pane);
      } else {
        node.put("splitId", new UUID(2, i).toString()).put("axis", "X").put("ratio", 0.5);
        node.putObject("first").put("paneId", pane);
        node = node.putObject("second");
      }
    }
    return result;
  }

  @Test
  void validatesAllNodesAndBindings() {
    var full = tree(8);
    assertEquals(full, TabInput.layout(full));
    assertThrows(DomainException.class, () -> TabInput.layout(tree(9)));
    var body = tree(2).toString();
    for (String invalid :
        List.of(
            body.replace("0.5", "1"),
            body.replace(new UUID(1, 2).toString(), new UUID(1, 1).toString()),
            body.replace("123", "0123"),
            body.replace("\"123\"", "123"),
            body.replace("\"axis\"", "\"focusedPaneId\":null,\"axis\""),
            body.replace("directory", "leaseKey"),
            body.replace("paneId", "draft"))) {
      assertThrows(DomainException.class, () -> TabInput.layout(json.readTree(invalid)));
    }
    var oversized = json.readTree(full.toString().replace("/src", "x".repeat(4096)));
    assertThrows(DomainException.class, () -> TabInput.layout(oversized));
    ((ObjectNode) full.get("bindings")).remove(new UUID(1, 8).toString());
    assertThrows(DomainException.class, () -> TabInput.layout(full));
  }
}
