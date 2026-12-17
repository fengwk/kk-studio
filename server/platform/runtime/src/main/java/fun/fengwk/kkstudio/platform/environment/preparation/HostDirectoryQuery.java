package fun.fengwk.kkstudio.platform.environment.preparation;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;

/**
 * Omit the path for the daemon account's home. The cursor is a child name, never a host command.
 */
public record HostDirectoryQuery(@Nullable String path, @Nullable String after) {
  public HostDirectoryQuery {
    if (path != null
        && (!validText(path)
            || !(DaemonWorkdirSyntax.isAbsolutePath(path, DaemonOperatingSystem.LINUX)
                || DaemonWorkdirSyntax.isAbsolutePath(path, DaemonOperatingSystem.WINDOWS)))) {
      throw DomainException.validation("path", "Expected an absolute host directory");
    }
    if (after != null && (path == null || !validChild(after))) {
      throw DomainException.validation("after", "Expected a child directory cursor and path");
    }
  }

  static boolean validText(String value) {
    return value != null
        && !value.isBlank()
        && value.length() <= DaemonWorkdirSyntax.MAX_LENGTH
        && value.codePoints().noneMatch(Character::isISOControl);
  }

  static boolean validChild(String name) {
    return validText(name) && !name.contains("/") && !name.equals(".") && !name.equals("..");
  }
}
