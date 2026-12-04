package fun.fengwk.kkstudio.common.resource;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds shared file references in model-visible text. */
public final class ResourceUri {

  private static final Pattern FILE_REFERENCE =
      Pattern.compile(
          "resource://files/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?![A-Za-z0-9_%.-])");

  private ResourceUri() {}

  public static List<UUID> referencedFiles(String text) {
    Matcher matcher = FILE_REFERENCE.matcher(Objects.requireNonNull(text, "text"));
    List<UUID> ids = new ArrayList<>();
    while (matcher.find()) {
      UUID id = UUID.fromString(matcher.group(1));
      if (!ids.contains(id)) {
        ids.add(id);
      }
    }
    return List.copyOf(ids);
  }
}
