package fun.fengwk.kkstudio.studio.workbench;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

final class TabInput {
  private static final Pattern UUID =
      Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
  private final Set<String> ids = new HashSet<>();
  private final Set<String> panes = new HashSet<>();

  static void require(boolean valid) {
    if (!valid) {
      throw DomainException.validation("workbench_tab", "Invalid workbench tab");
    }
  }

  static long positive(String value) {
    require(value != null);
    try {
      return DecimalLongs.parsePositive(value, "id");
    } catch (IllegalArgumentException ex) {
      throw DomainException.validation("workbench_tab", "Expected a positive decimal string");
    }
  }

  static void fields(JsonNode node, String... allowed) {
    require(node.isObject() && Set.of(allowed).containsAll(node.propertyNames()));
  }

  static String text(JsonNode node, int max) {
    require(node.isString());
    String value = node.stringValue();
    require(
        value.length() <= max
            && !value.isBlank()
            && value.chars().noneMatch(Character::isISOControl)
            && StandardCharsets.UTF_8.newEncoder().canEncode(value));
    return value;
  }

  static String title(JsonNode body) {
    return body.hasNonNull("title") ? text(body.get("title"), 128) : null;
  }

  static ObjectNode layout(JsonNode node) {
    fields(node, "layout", "bindings");
    var tree = new TabInput();
    tree.visit(node.path("layout"), 1);
    var bindings = node.path("bindings");
    require(bindings.isObject() && tree.panes.equals(bindings.propertyNames()));
    for (String pane : tree.panes) {
      binding(bindings.get(pane));
    }
    require(node.toString().getBytes(StandardCharsets.UTF_8).length <= 32768);
    return (ObjectNode) node;
  }

  private void visit(JsonNode node, int depth) {
    require(depth <= 8 && node.isObject());
    boolean leaf = node.has("paneId");
    String id = text(node.path(leaf ? "paneId" : "splitId"), 36);
    require(UUID.matcher(id).matches() && ids.add(id));
    if (leaf) {
      fields(node, "paneId");
      panes.add(id);
      require(panes.size() <= 8);
      return;
    }
    fields(node, "splitId", "axis", "ratio", "first", "second");
    require(Set.of("X", "Y").contains(text(node.path("axis"), 1)));
    var ratio = node.path("ratio");
    require(ratio.isNumber() && ratio.doubleValue() > 0 && ratio.doubleValue() < 1);
    visit(node.path("first"), depth + 1);
    visit(node.path("second"), depth + 1);
  }

  private static void binding(JsonNode node) {
    switch (text(node.path("kind"), 6)) {
      case "empty" -> fields(node, "kind");
      case "thread" -> {
        fields(node, "kind", "threadId");
        positive(text(node.path("threadId"), 19));
      }
      case "vscode" -> {
        fields(node, "kind", "environmentId", "directory");
        positive(text(node.path("environmentId"), 19));
        if (node.has("directory")) {
          text(node.get("directory"), 4096);
        }
      }
      default -> throw DomainException.validation("workbench_tab", "Unsupported binding");
    }
  }
}
