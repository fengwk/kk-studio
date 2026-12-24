package fun.fengwk.kkstudio.platform.catalog.skill;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSourceTree.Item;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 从 {@code git cat-file --batch} 逐个取回文件，为每个技能生成确定性 ZIP。 */
final class SkillSourcePackager {

  private static final LocalDateTime ENTRY_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);
  private static final int MAX_ARCHIVE_BYTES = 17 << 20;
  private static final int MAX_HEADER_BYTES = 128;

  private final OutputStream requests;
  private final InputStream objects;

  SkillSourcePackager(OutputStream requests, InputStream objects) {
    this.requests = requests;
    this.objects = new BufferedInputStream(objects);
  }

  List<Candidate> pack(SkillSourceTree tree) throws IOException {
    List<Candidate> candidates = new ArrayList<>();
    Map<String, String> pathByName = new HashMap<>();
    for (Map.Entry<String, List<Item>> skill : tree.skills().entrySet()) {
      Candidate candidate = pack(skill.getKey(), skill.getValue());
      String previous = pathByName.putIfAbsent(candidate.name(), candidate.path());
      if (previous != null) {
        throw DomainException.validationReason(
            "SKILL_NAME_DUPLICATE",
            "skills at " + previous + " and " + candidate.path() + " have the same name");
      }
      candidates.add(candidate);
    }
    return candidates;
  }

  private Candidate pack(String root, List<Item> items) throws IOException {
    SkillSourceMetadata metadata = null;
    ByteArrayOutputStream archive = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(archive, StandardCharsets.UTF_8)) {
      for (Item item : items) {
        byte[] content = fetch(item);
        if (item.path().equals(SkillSourceTree.SKILL_FILE)) {
          metadata = parseMetadata(root, content);
        }
        ZipEntry entry = new ZipEntry(item.path());
        // 不压缩：Deflate 输出随 zlib 版本变化，会让相同内容在运行时升级后得到不同摘要。
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(content.length);
        CRC32 crc = new CRC32();
        crc.update(content);
        entry.setCrc(crc.getValue());
        entry.setTimeLocal(ENTRY_TIME);
        if (item.executable()) {
          entry.setComment("x");
        }
        zip.putNextEntry(entry);
        zip.write(content);
        zip.closeEntry();
      }
    }
    if (archive.size() > MAX_ARCHIVE_BYTES) {
      throw DomainException.validationReason(
          "SKILL_SOURCE_LIMIT_EXCEEDED",
          "skill at " + root + " has a package larger than " + MAX_ARCHIVE_BYTES + " bytes");
    }
    return new Candidate(root, metadata.name(), metadata.description(), archive.toByteArray());
  }

  private static SkillSourceMetadata parseMetadata(String root, byte[] content) {
    try {
      return SkillSourceMetadata.parse(content);
    } catch (IllegalArgumentException error) {
      throw DomainException.validationReason(
          "SKILL_INVALID", "skill at " + root + " is invalid: " + error.getMessage());
    }
  }

  private byte[] fetch(Item item) throws IOException {
    requests.write((item.object() + "\n").getBytes(StandardCharsets.US_ASCII));
    requests.flush();
    String expected = item.object() + " blob " + item.size();
    if (!readHeader().equals(expected)) {
      throw new IOException("unexpected object header");
    }
    byte[] content = objects.readNBytes(Math.toIntExact(item.size()));
    if (content.length != item.size() || objects.read() != '\n') {
      throw new EOFException("truncated object");
    }
    return content;
  }

  private String readHeader() throws IOException {
    StringBuilder header = new StringBuilder();
    for (int value = objects.read(); value != '\n'; value = objects.read()) {
      if (value < 0 || header.length() == MAX_HEADER_BYTES) {
        throw new IOException("unexpected object header");
      }
      header.append((char) value);
    }
    return header.toString();
  }
}
