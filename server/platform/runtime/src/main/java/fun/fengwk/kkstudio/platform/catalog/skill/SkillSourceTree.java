package fun.fengwk.kkstudio.platform.catalog.skill;

import fun.fengwk.kkstudio.common.error.DomainException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 不可信提交的完整文件清单。
 *
 * <p>整棵树在读取任何文件内容之前校验完毕：路径、类型、重名、层级、数量与声明大小有一项不合规就整体拒绝，不跳过个别条目。
 */
record SkillSourceTree(Map<String, List<Item>> skills) {

  static final String SKILL_FILE = "SKILL.md";

  /** 安装端写在技能根目录的元数据文件，源仓库不得占用。 */
  static final String RESERVED_FILE = ".kk-studio-skill.json";

  static final String ROOT = ".";
  static final int MAX_SKILLS = 128;
  static final int MAX_SKILL_FILES = 512;
  static final int MAX_FILES = 4096;
  static final int MAX_ENTRIES = 16384;
  static final int MAX_DEPTH = 12;
  static final int MAX_PATH_BYTES = 1024;
  static final int MAX_COMPONENT_BYTES = 255;
  static final long MAX_SOURCE_BYTES = 128L << 20;
  static final long MAX_SKILL_BYTES = 16L << 20;
  static final long MAX_SKILL_FILE_BYTES = 64L << 10;

  // mode、type、object、size 四列加分隔符的宽裕上限。
  private static final int MAX_RECORD_BYTES = MAX_PATH_BYTES + 256;
  private static final Pattern HEADER =
      Pattern.compile("([0-7]{6}) ([a-z]+) ([0-9a-f]{40}) +([0-9]{1,18}|-)");
  private static final Pattern WINDOWS_RESERVED =
      Pattern.compile("(?i)(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?");

  /** 一个普通文件；{@code path} 相对所属技能根目录。 */
  record Item(String path, String object, long size, boolean executable) {}

  /** 读取 {@code git ls-tree -r -t -l -z} 的输出；超限时立即停止读取。 */
  static SkillSourceTree read(InputStream input) throws IOException {
    BufferedInputStream records = new BufferedInputStream(input);
    List<Item> files = new ArrayList<>();
    Set<String> foldedPaths = new HashSet<>();
    long totalBytes = 0;
    for (byte[] line = next(records); line != null; line = next(records)) {
      int tab = 0;
      while (tab < line.length && line[tab] != '\t') {
        tab++;
      }
      Matcher header = HEADER.matcher(new String(line, 0, tab, StandardCharsets.ISO_8859_1));
      if (tab == line.length || !header.matches()) {
        throw new IOException("unexpected ls-tree record");
      }
      String path = decodePath(line, tab + 1);
      String mode = header.group(1);
      boolean directory = mode.equals("040000");
      requireSafePath(path, directory);
      if (!foldedPaths.add(fold(path))) {
        throw unsafe("contains paths that collide on case-insensitive file systems");
      }
      if (foldedPaths.size() > MAX_ENTRIES) {
        throw limit("contains more than " + MAX_ENTRIES + " entries");
      }
      if (directory) {
        continue;
      }
      if (!mode.equals("100644") && !mode.equals("100755")) {
        throw unsafe("contains a symbolic link, submodule or special entry");
      }
      if (files.size() == MAX_FILES) {
        throw limit("contains more than " + MAX_FILES + " files");
      }
      if (header.group(4).equals("-")) {
        throw new IOException("missing object size");
      }
      long size = Long.parseLong(header.group(4));
      totalBytes += size;
      if (size > MAX_SOURCE_BYTES || totalBytes > MAX_SOURCE_BYTES) {
        throw limit("exceeds " + MAX_SOURCE_BYTES + " bytes unpacked");
      }
      files.add(new Item(path, header.group(3), size, mode.equals("100755")));
    }
    return new SkillSourceTree(group(files));
  }

  /** 最外层 SKILL.md 决定技能边界，技能内部的同名文件只是内容。 */
  private static Map<String, List<Item>> group(List<Item> files) {
    Set<String> roots = new HashSet<>();
    for (Item file : files) {
      if (file.path().equals(SKILL_FILE)) {
        roots.add(ROOT);
      } else if (file.path().endsWith("/" + SKILL_FILE)) {
        roots.add(file.path().substring(0, file.path().length() - SKILL_FILE.length() - 1));
      }
    }
    Map<String, List<Item>> skills = new TreeMap<>();
    for (Item file : files) {
      String root = outermostRoot(roots, file.path());
      if (root != null) {
        String relative =
            root.equals(ROOT) ? file.path() : file.path().substring(root.length() + 1);
        skills
            .computeIfAbsent(root, ignored -> new ArrayList<>())
            .add(new Item(relative, file.object(), file.size(), file.executable()));
      }
    }
    if (skills.size() > MAX_SKILLS) {
      throw limit("contains more than " + MAX_SKILLS + " skills");
    }
    for (List<Item> items : skills.values()) {
      if (items.size() > MAX_SKILL_FILES) {
        throw limit("has a skill with more than " + MAX_SKILL_FILES + " files");
      }
      long bytes = 0;
      for (Item item : items) {
        if (fold(item.path().split("/", 2)[0]).equals(RESERVED_FILE)) {
          throw unsafe("has a skill that contains the reserved name " + RESERVED_FILE);
        }
        bytes += item.size();
        if (item.path().equals(SKILL_FILE) && item.size() > MAX_SKILL_FILE_BYTES) {
          throw limit("has a SKILL.md larger than " + MAX_SKILL_FILE_BYTES + " bytes");
        }
      }
      if (bytes > MAX_SKILL_BYTES) {
        throw limit("has a skill larger than " + MAX_SKILL_BYTES + " bytes");
      }
      items.sort((left, right) -> left.path().compareTo(right.path()));
    }
    return skills;
  }

  private static String outermostRoot(Set<String> roots, String path) {
    if (roots.contains(ROOT)) {
      return ROOT;
    }
    for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
      if (roots.contains(path.substring(0, slash))) {
        return path.substring(0, slash);
      }
    }
    return null;
  }

  private static byte[] next(InputStream input) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream(128);
    for (int value = input.read(); value != 0; value = input.read()) {
      if (value < 0) {
        if (line.size() == 0) {
          return null;
        }
        throw new EOFException("truncated ls-tree record");
      }
      if (line.size() == MAX_RECORD_BYTES) {
        throw limit("has a path longer than " + MAX_PATH_BYTES + " bytes");
      }
      line.write(value);
    }
    return line.toByteArray();
  }

  private static String decodePath(byte[] line, int offset) {
    if (line.length - offset > MAX_PATH_BYTES) {
      throw limit("has a path longer than " + MAX_PATH_BYTES + " bytes");
    }
    byte[] raw = new byte[line.length - offset];
    System.arraycopy(line, offset, raw, 0, raw.length);
    try {
      return SkillSourceText.decodeUtf8(raw);
    } catch (CharacterCodingException error) {
      throw unsafe("contains a path that is not valid UTF-8");
    }
  }

  private static void requireSafePath(String path, boolean directory) {
    String[] components = path.split("/", -1);
    if ((directory ? components.length : components.length - 1) > MAX_DEPTH) {
      throw limit("is nested deeper than " + MAX_DEPTH + " directories");
    }
    for (String component : components) {
      if (component.isEmpty()
          || component.equalsIgnoreCase(".git")
          || component.endsWith(".")
          || component.endsWith(" ")
          || SkillSourceText.utf8Length(component) > MAX_COMPONENT_BYTES
          || WINDOWS_RESERVED.matcher(component).matches()
          || component
              .chars()
              .anyMatch(c -> Character.isISOControl(c) || "\\<>:\"|?*".indexOf(c) >= 0)) {
        throw unsafe("contains a path that is not portable or safe to extract");
      }
    }
  }

  private static String fold(String path) {
    // 先大写再小写才能合并 ß/ss、σ/ς 等大小写不敏感文件系统视为相同的名称。
    String folded =
        Normalizer.normalize(path, Normalizer.Form.NFD)
            .toUpperCase(Locale.ROOT)
            .toLowerCase(Locale.ROOT);
    return Normalizer.normalize(folded, Normalizer.Form.NFC);
  }

  private static DomainException unsafe(String problem) {
    return DomainException.validationReason("SKILL_SOURCE_UNSAFE", "skill repository " + problem);
  }

  private static DomainException limit(String problem) {
    return DomainException.validationReason(
        "SKILL_SOURCE_LIMIT_EXCEEDED", "skill repository " + problem);
  }
}
