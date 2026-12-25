package fun.fengwk.kkstudio.platform.catalog.skill;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

import fun.fengwk.kkstudio.common.text.NullCharacters;

import java.io.StringReader;
import java.nio.charset.CharacterCodingException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * SKILL.md front matter 中的名称与说明。
 *
 * <p>判定与 Daemon 的 {@code internal/skillset} 对齐，否则 Studio 收下的技能在环境里会被忽略。只组合 YAML 节点，不构造任何对象。
 *
 * @throws IllegalArgumentException 内容不合规；消息固定，不含文件内容
 */
record SkillSourceMetadata(String name, String description) {

  static SkillSourceMetadata parse(byte[] data) {
    String text;
    try {
      text = SkillSourceText.decodeUtf8(data);
    } catch (CharacterCodingException error) {
      throw new IllegalArgumentException("SKILL.md is not valid UTF-8");
    }
    String frontMatter = frontMatter(text.startsWith("\ufeff") ? text.substring(1) : text);
    MappingNode root;
    try {
      root = singleMapping(frontMatter);
    } catch (RuntimeException error) {
      // YAML 错误文本可能带有文件片段，不向外传递。
      throw new IllegalArgumentException("front matter is not one valid YAML object");
    }
    String name = requireText(root, "name");
    String description = NullCharacters.replace(requireText(root, "description"));
    AgentSkillNames.require(name);
    return new SkillSourceMetadata(name, description);
  }

  private static String frontMatter(String text) {
    int start = -1;
    for (int position = 0; position < text.length(); ) {
      int newline = text.indexOf('\n', position);
      int end = newline < 0 ? text.length() : newline;
      boolean delimiter = isDelimiter(text.substring(position, end));
      if (start < 0) {
        if (!delimiter) {
          break;
        }
        start = Math.min(end + 1, text.length());
      } else if (delimiter) {
        return text.substring(start, position);
      }
      position = end + 1;
    }
    throw new IllegalArgumentException("SKILL.md must start with YAML front matter between ---");
  }

  private static boolean isDelimiter(String line) {
    int end = line.length();
    while (end > 0 && " \t\r".indexOf(line.charAt(end - 1)) >= 0) {
      end--;
    }
    return line.substring(0, end).equals("---");
  }

  private static MappingNode singleMapping(String frontMatter) {
    LoaderOptions options = new LoaderOptions();
    DumperOptions dumper = new DumperOptions();
    Yaml yaml =
        new Yaml(
            new SafeConstructor(options),
            new Representer(dumper),
            dumper,
            options,
            new DaemonResolver());
    Iterator<Node> documents = yaml.composeAll(new StringReader(frontMatter)).iterator();
    if (!documents.hasNext()) {
      throw new IllegalArgumentException("no document");
    }
    MappingNode root = (MappingNode) documents.next();
    if (documents.hasNext()) {
      throw new IllegalArgumentException("multiple documents");
    }
    Set<String> keys = new HashSet<>();
    for (NodeTuple entry : root.getValue()) {
      if (entry.getKeyNode() instanceof ScalarNode key && !keys.add(key.getValue())) {
        throw new IllegalArgumentException("duplicate key");
      }
    }
    return root;
  }

  private static String requireText(MappingNode root, String field) {
    for (NodeTuple entry : root.getValue()) {
      if (entry.getKeyNode() instanceof ScalarNode key
          && key.getValue().equals(field)
          && entry.getValueNode() instanceof ScalarNode value
          && value.getTag().equals(Tag.STR)
          // 值位于键之前说明它是别名；Daemon 不展开别名。
          && value.getStartMark().getIndex() >= key.getEndMark().getIndex()) {
        String text = SkillSourceText.trim(value.getValue());
        if (!text.isEmpty()) {
          return text;
        }
      }
    }
    throw new IllegalArgumentException(
        "front matter requires non-blank name and description strings");
  }

  /** 默认解析器按 YAML 1.1 把 yes/on 与 1:30 视为布尔和整数，Daemon 把它们当作字符串。 */
  private static final class DaemonResolver extends Resolver {

    @Override
    protected void addImplicitResolvers() {
      addImplicitResolver(
          Tag.BOOL, Pattern.compile("true|True|TRUE|false|False|FALSE"), "tTfF", 10);
      addImplicitResolver(
          Tag.INT,
          Pattern.compile("[-+]?(?:0[bB][01_]+|0[oO]?[0-7_]+|0[xX][0-9a-fA-F_]+|[0-9][0-9_]*)"),
          "-+0123456789");
      addImplicitResolver(
          Tag.FLOAT,
          Pattern.compile(
              "[-+]?(?:\\.[0-9][0-9_]*|[0-9][0-9_]*(?:\\.[0-9_]*)?)(?:[eE][-+]?[0-9]+)?"
                  + "|[-+]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN)"),
          "-+0123456789.");
      addImplicitResolver(Tag.MERGE, MERGE, "<", 10);
      addImplicitResolver(Tag.NULL, NULL, "~nN\0", 10);
      addImplicitResolver(Tag.NULL, EMPTY, null, 10);
      addImplicitResolver(Tag.TIMESTAMP, TIMESTAMP, "0123456789", 50);
    }
  }
}
