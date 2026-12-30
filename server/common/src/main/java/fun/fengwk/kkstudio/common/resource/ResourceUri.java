package fun.fengwk.kkstudio.common.resource;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds shared file references in model-visible text. */
public final class ResourceUri {

  // ASCII sentence punctuation only terminates a reference at a text boundary, not in .png or
  // ;param.
  // '?' and '#' are always URI continuations, even for an empty query or fragment.
  private static final String TEXT_END = "[\\s\\p{Z}\\p{Pe}\\p{Pf}\"'`>，。！？、；：…]";
  private static final Pattern FILE_REFERENCE =
      Pattern.compile(
          "(?<![^\\s\\p{Z}\\p{Ps}\\p{Pi}\"'`<，。！？、；：…])"
              + "resource://files/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
              + "(?=[.,!;:]*(?:$|"
              + TEXT_END
              + "))");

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
