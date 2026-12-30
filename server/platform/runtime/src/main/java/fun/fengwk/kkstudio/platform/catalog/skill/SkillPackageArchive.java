package fun.fengwk.kkstudio.platform.catalog.skill;

import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.Candidate;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillSource.SourceFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 只接受经 SkillSourceTree 校验的文件；技能名不参与路径构造。 */
final class SkillPackageArchive {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final int MAX_MANIFEST = 1 << 20;
  private static final int MAX_CONTENT = 32 << 20;
  private static final int MAX_ZIP = 40 << 20;

  private record Skill(String name, String description, String path) {}

  private record Manifest(String name, String description, List<Skill> skills) {}

  static byte[] build(String name, String description, List<Candidate> selected) {
    List<Skill> skills = new ArrayList<>();
    long size = 0;
    for (Candidate candidate : selected) {
      skills.add(
          new Skill(
              candidate.name(), candidate.description(), "skills/" + skills.size() + "/SKILL.md"));
      for (SourceFile file : candidate.files()) {
        size += file.content().length;
      }
    }
    byte[] manifest = JSON.writeValueAsBytes(new Manifest(name, description, skills));
    if (manifest.length > MAX_MANIFEST || size + manifest.length > MAX_CONTENT) {
      throw limit();
    }
    var output = new ByteArrayOutputStream((int) size + manifest.length + 1024);
    try (var zip = new ZipOutputStream(output)) {
      write(zip, "manifest.json", manifest, false);
      for (int i = 0; i < selected.size(); i++) {
        for (SourceFile file : selected.get(i).files()) {
          write(zip, "skills/" + i + "/" + file.path(), file.content(), file.executable());
        }
      }
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
    if (output.size() > MAX_ZIP) {
      throw limit();
    }
    byte[] bytes = output.toByteArray();
    setUnixModes(bytes);
    return bytes;
  }

  private static DomainException limit() {
    return DomainException.validationReason(
        "SKILL_PACKAGE_LIMIT_EXCEEDED",
        "skill package exceeds 1 MiB manifest, 32 MiB unpacked or 40 MiB ZIP limit");
  }

  private static void write(ZipOutputStream zip, String path, byte[] data, boolean executable)
      throws IOException {
    ZipEntry entry = new ZipEntry(path);
    entry.setTimeLocal(LocalDateTime.of(1980, 1, 2, 0, 0));
    entry.setMethod(ZipEntry.STORED);
    entry.setSize(data.length);
    CRC32 crc = new CRC32();
    crc.update(data);
    entry.setCrc(crc.getValue());
    if (executable) {
      entry.setComment("x");
    }
    zip.putNextEntry(entry);
    zip.write(data);
    zip.closeEntry();
  }

  /** JDK 无 Unix mode setter。仅处理本类生成的无归档注释、非 ZIP64 中央目录。 */
  private static void setUnixModes(byte[] bytes) {
    ByteBuffer zip = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    int end = bytes.length - ZipEntry.ENDHDR;
    int offset = zip.getInt(end + ZipEntry.ENDOFF);
    while (offset < end) {
      int comment = zip.getShort(offset + ZipEntry.CENCOM);
      zip.put(offset + ZipEntry.CENVEM + 1, (byte) 3);
      zip.putInt(offset + ZipEntry.CENATX, (comment == 1 ? 0100755 : 0100644) << 16);
      offset +=
          ZipEntry.CENHDR
              + zip.getShort(offset + ZipEntry.CENNAM)
              + zip.getShort(offset + ZipEntry.CENEXT)
              + comment;
    }
  }
}
