package fun.fengwk.kkstudio.platform.environment.preparation;

import java.util.List;

/**
 * One bounded, non-recursive page. Paths use '/' even on Windows; at a volume root parent == path.
 */
public record HostDirectoryPage(
    String path, String parent, List<String> roots, List<String> directories, boolean hasMore) {
  public HostDirectoryPage {
    if (!HostDirectoryQuery.validText(path)
        || !HostDirectoryQuery.validText(parent)
        || roots == null
        || roots.isEmpty()
        || roots.size() > 27
        || !roots.stream().allMatch(HostDirectoryQuery::validText)
        || directories == null
        || directories.size() > 64
        || !directories.stream().allMatch(HostDirectoryQuery::validChild)
        || (hasMore && directories.isEmpty())) {
      throw new IllegalArgumentException("Invalid host directory page");
    }
    roots = List.copyOf(roots);
    directories = List.copyOf(directories);
  }
}
