package fun.fengwk.kkstudio.platform.harness.thread.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class TurnSystemMessageProjectorTest {

  private static final String ROLE = "1-role";
  private static final String RULES = "6-host-rules";

  /** A path without any baseline gets the current prompt in canonical section order. */
  @Test
  void startsWithCurrentSectionsOnANewPath() {
    assertEquals(
        List.of("Current role\n\nCurrent rules"),
        project(path(), currentSections(), ProviderType.ANTHROPIC, true));
  }

  /** Without both Claude protocol and model capability, only the current section values matter. */
  @ParameterizedTest
  @CsvSource({"OPENAI_RESPONSES, true", "ANTHROPIC, false"})
  void collapsesHistoryWhenIncrementalSystemMessagesAreUnavailable(
      ProviderType providerType, boolean incrementalCapability) {
    EntryPath history =
        path(
            baseline(Map.of(ROLE, "Old role", "4-skills", "Removed skill")),
            new SystemPayload(Map.of(ROLE, "Previous role"), List.of(), List.of(), false));

    assertEquals(
        List.of("Current role\n\nCurrent rules"),
        project(history, currentSections(), providerType, incrementalCapability));
  }

  /**
   * Restart replay at the latest baseline, then append the pending section change for budgeting.
   */
  @Test
  void replaysLatestBaselineStoredDeltaAndPendingChangeInOrder() {
    EntryPath history =
        path(
            baseline(Map.of(ROLE, "Obsolete role")),
            new SystemPayload(Map.of(ROLE, "Obsolete update"), List.of(), List.of(), false),
            baseline(Map.of(ROLE, "Current role", RULES, "Original rules")),
            new SystemPayload(Map.of(RULES, "Stored rules"), List.of(), List.of(), false));

    assertEquals(
        List.of(
            "Current role\n\nOriginal rules",
            "This section replaces the earlier [6-host-rules] section.\n\nStored rules",
            "The [6-host-rules] section has been removed."),
        project(history, Map.of(ROLE, "Current role"), ProviderType.ANTHROPIC, true));
  }

  /** Tool-only history and unchanged named text must not add empty system messages. */
  @Test
  void omitsToolOnlyAndUnchangedTextFromReplay() {
    ProviderToolDefinition tool = new ProviderToolDefinition("read", "Read a file", "{}");
    EntryPath history =
        path(
            baseline(Map.of(ROLE, "Current role", RULES, "Current rules")),
            new SystemPayload(Map.of(), List.of(tool), List.of(), false));

    assertEquals(
        List.of("Current role\n\nCurrent rules"),
        project(history, currentSections(), ProviderType.ANTHROPIC, true));
  }

  private static Map<String, String> currentSections() {
    Map<String, String> sections = new LinkedHashMap<>();
    sections.put(RULES, "Current rules");
    sections.put(ROLE, "Current role");
    return sections;
  }

  private static List<String> project(
      EntryPath path, Map<String, String> sections, ProviderType provider, boolean incremental) {
    AgentTurnContext context = mock(AgentTurnContext.class);
    when(context.systemSections()).thenReturn(sections);
    ModelDescriptor model =
        new ModelDescriptor(
            "provider",
            "model",
            "wire-model",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            incremental,
            false);
    return TurnSystemMessageProjector.project(path, context, provider, model);
  }

  private static SystemPayload baseline(Map<String, String> sections) {
    return new SystemPayload(sections, List.of(), List.of(), true);
  }

  private static EntryPath path(SystemPayload... systemEntries) {
    UUID sessionId = new UUID(1, 0);
    BranchSettings settings =
        new BranchSettings(
            UUID.nameUUIDFromBytes("assistant".getBytes(StandardCharsets.UTF_8)),
            new ExecutionSelection("builtin", "{}"));
    List<Entry> entries = new ArrayList<>();
    entries.add(
        new Entry(new UUID(0, 1), sessionId, null, new RootPayload(settings), Instant.EPOCH));
    for (SystemPayload payload : systemEntries) {
      entries.add(
          new Entry(
              new UUID(0, entries.size() + 1L),
              sessionId,
              entries.getLast().id(),
              payload,
              Instant.EPOCH));
    }
    return new EntryPath(entries);
  }
}
