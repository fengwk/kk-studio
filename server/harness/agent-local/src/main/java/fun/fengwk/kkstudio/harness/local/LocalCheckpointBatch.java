package fun.fengwk.kkstudio.harness.local;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint.Part;
import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint.Parts;

import java.util.ArrayList;
import java.util.List;

/** Tracks new parts for one storage batch, without modifying the per-frame projection. */
public final class LocalCheckpointBatch {
  private static final int MAX_CHUNK_CHARS = 16 * 1024;

  private final List<Fragment> suffix = new ArrayList<>();
  private Parts prefix;
  private boolean previousContent;
  private boolean hasJoin;

  /** A null frame marks a batch event without an accepted native frame. */
  public void observe(
      @Nullable LocalStepFrame frame, LocalStepCheckpoint before, LocalStepCheckpoint after) {
    var open = after.openStep();
    var old = before.openStep();
    boolean sameStep = open != null && old != null && open.number() == old.number();
    if (!sameStep) {
      clearSuffix();
    }
    Parts previous = sameStep ? old.contents() : null;
    Parts current = open == null ? null : open.contents();
    if (current == previous) {
      // Includes ignored/duplicate frames, non-content events and sideband frames.
      previousContent = false;
      return;
    }
    if (current == null || current.tail() != previous) {
      // Only track nodes known to have been appended in this batch.
      clearSuffix();
      return;
    }
    if (suffix.isEmpty()) {
      prefix = previous;
    }
    Part part = current.head();
    boolean content =
        (frame instanceof LocalStepFrame.Text || frame instanceof LocalStepFrame.Thinking)
            && !part.value().isEmpty();
    boolean join =
        content
            && previousContent
            && frame.seq() - 1 == before.lastSeq()
            && part.kind().equals(previous.head().kind())
            // Do not form a surrogate pair across separately encoded strings.
            && !(Character.isHighSurrogate(
                    previous.head().value().charAt(previous.head().value().length() - 1))
                && Character.isLowSurrogate(part.value().charAt(0)));
    suffix.add(new Fragment(part, join));
    hasJoin |= join;
    previousContent = content;
  }

  private void clearSuffix() {
    suffix.clear();
    prefix = null;
    previousContent = false;
    hasJoin = false;
  }

  /** Compact only the newly appended suffix; the already persisted prefix is shared unchanged. */
  public LocalStepCheckpoint forStorage(LocalStepCheckpoint checkpoint) {
    if (!hasJoin) {
      return checkpoint;
    }
    Parts parts = prefix;
    for (int i = 0; i < suffix.size(); ) {
      Part first = suffix.get(i++).part();
      StringBuilder text = null;
      int length = first.value().length();
      while (i < suffix.size() && suffix.get(i).joinPrevious()) {
        String next = suffix.get(i).part().value();
        if (next.length() > MAX_CHUNK_CHARS - length) {
          break;
        }
        if (text == null) {
          text = new StringBuilder(first.value());
        }
        text.append(next);
        length += next.length();
        i++;
      }
      parts = Parts.append(parts, text == null ? first : new Part(first.kind(), text.toString()));
    }
    return checkpoint.withOpenContents(parts);
  }

  private record Fragment(Part part, boolean joinPrevious) {}
}
