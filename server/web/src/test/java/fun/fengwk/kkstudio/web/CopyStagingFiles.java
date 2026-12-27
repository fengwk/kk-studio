package fun.fengwk.kkstudio.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** 目标 Daemon 跨环境复制的暂存文件：与目标文件同目录、每次复制唯一命名的 {@code .<目标名>.part.<id>}。 */
public final class CopyStagingFiles {

  private CopyStagingFiles() {}

  /** 列出目标文件当前的暂存文件；已被移除的不计入。 */
  public static List<Path> of(Path destination) throws IOException {
    String prefix = "." + destination.getFileName() + ".part.";
    try (var files = Files.list(destination.getParent())) {
      return files.filter(file -> file.getFileName().toString().startsWith(prefix)).toList();
    }
  }
}
