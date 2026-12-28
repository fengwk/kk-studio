package fun.fengwk.kkstudio.harness.builtin.model;

import static fun.fengwk.kkstudio.harness.builtin.ModelRequestSpecTestSupport.spec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResourceBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryBodyMessages;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Model request body semantics for native launch/terminal facts before and after TURN_START
 * materialization.
 */
class NativeLaunchModelHistoryTest {
  private static final ModelRequestMaterializer MATERIALIZER = new ModelRequestMaterializer();
  private static final UUID SESSION_ID = UUID.randomUUID();

  @Test
  void rejectedLaunchUserInputAppearsOnceAfterSwitchingToBuiltin() {
    var builder =
        new PathBuilder(
            new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}")));
    var localIdentity = identity("local", builder.settings.agentId());
    builder.add(
        NativeLaunchPayload.execution(
            localIdentity,
            builder.settings,
            UUID.randomUUID(),
            List.of(AgentMessage.user("prior native question"))));
    builder.add(
        NativeTerminalPayload.execution(
            localIdentity,
            builder.threadId,
            NativeTerminalStatus.FAILED,
            new AssistantError("LAUNCH_FAILED", "private native rejection detail"),
            List.of()));
    var builtinSettings =
        new BranchSettings(UUID.randomUUID(), BuiltinExecution.of(UUID.randomUUID(), "v1"));
    var builtinIdentity = identity("builtin", builtinSettings.agentId());
    builder.add(
        TurnStartPayload.execution(
            TurnStartReason.INPUT, builtinSettings, builder.threadId, null, builtinIdentity));
    builder.add(new MessagePayload(AgentMessage.user("next builtin question"), null, null));

    var request = MATERIALIZER.materialize(builder.path(), requestSpec());
    String body = textOf(request.messages());
    assertEquals(1, occurrences(body, "prior native question"));
    assertEquals(1, occurrences(body, "next builtin question"));
    assertFalse(body.contains("private native rejection detail"));
  }

  @Test
  void materializedLaunchTurnStartDoesNotDuplicateUserInputAndBoundaryWindowHolds() {
    var builder =
        new PathBuilder(
            new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}")));
    var identity = identity("local", builder.settings.agentId());
    builder.add(
        NativeLaunchPayload.execution(
            identity,
            builder.settings,
            builder.threadId,
            List.of(AgentMessage.user("one user text"))));
    UUID startId = UUID.randomUUID();
    builder.addWithId(
        startId,
        TurnStartPayload.execution(
            TurnStartReason.INPUT, builder.settings, builder.threadId, null, identity));
    builder.add(new MessagePayload(AgentMessage.user("one user text"), null, null));
    builder.add(
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("reply"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
            null));
    builder.add(new TurnEndPayload(startId, TurnEndOutcome.COMPLETED, false, null));

    var request = MATERIALIZER.materialize(builder.path(), requestSpec());
    assertEquals(1, occurrences(textOf(request.messages()), "one user text"));

    List<Entry> windowEntries =
        List.of(
            launchEntry(builder, "launch A"),
            launchEntry(builder, "launch B"),
            new Entry(
                UUID.randomUUID(),
                SESSION_ID,
                UUID.randomUUID(),
                TurnStartPayload.execution(
                    TurnStartReason.INPUT, builder.settings, builder.threadId, null, identity),
                Instant.EPOCH));
    assertEquals(
        List.of(AgentMessage.user("launch A")), HistoryBodyMessages.bodyMessages(windowEntries, 0));
    assertEquals(List.of(), HistoryBodyMessages.bodyMessages(windowEntries, 1));
  }

  @Test
  void unansweredSteerInputEntersModelContextAtTerminalPosition() {
    var builder =
        new PathBuilder(
            new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}")));
    var identity = identity("local", builder.settings.agentId());
    builder.add(
        NativeLaunchPayload.execution(
            identity,
            builder.settings,
            builder.threadId,
            List.of(AgentMessage.user("first input"))));
    builder.add(
        NativeTerminalPayload.execution(
            identity,
            builder.threadId,
            NativeTerminalStatus.CANCELLED,
            null,
            List.of(AgentMessage.user("unanswered steer body"))));

    var request = MATERIALIZER.materialize(builder.path(), requestSpec());
    String body = textOf(request.messages());
    assertEquals(1, occurrences(body, "first input"));
    assertEquals(1, occurrences(body, "unanswered steer body"));
    assertTrue(body.indexOf("first input") < body.indexOf("unanswered steer body"));
  }

  @Test
  void resourceInLaunchInputMaterializesIntoProviderResourceBlock() {
    UUID blobId = UUID.randomUUID();
    var builder =
        new PathBuilder(
            new BranchSettings(UUID.randomUUID(), new ExecutionSelection("local", "{}")));
    var identity = identity("local", builder.settings.agentId());
    builder.add(
        NativeLaunchPayload.execution(
            identity,
            builder.settings,
            builder.threadId,
            List.of(
                new AgentMessage(
                    AgentMessageRole.USER,
                    List.of(ResourceMessageContent.media(blobId, "note.png"))))));

    var request = MATERIALIZER.materialize(builder.path(), requestSpec());
    var blocks =
        request.messages().stream().flatMap(message -> message.contents().stream()).toList();
    var resource =
        blocks.stream()
            .filter(ProviderResourceBlock.class::isInstance)
            .map(ProviderResourceBlock.class::cast)
            .findFirst();
    assertTrue(resource.isPresent(), "launch input resource must materialize: " + blocks);
    assertEquals(blobId, resource.orElseThrow().blobId());
    assertEquals("note.png", resource.orElseThrow().name());
  }

  private static String textOf(List<ProviderMessage> messages) {
    var text = new StringBuilder();
    for (ProviderMessage message : messages) {
      for (var block : message.contents()) {
        if (block instanceof ProviderTextBlock part) {
          text.append(part.text()).append('\n');
        }
      }
    }
    return text.toString();
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    int from = 0;
    while (true) {
      int index = text.indexOf(needle, from);
      if (index < 0) {
        return count;
      }
      count++;
      from = index + needle.length();
    }
  }

  private static ModelRequestSpec requestSpec() {
    return spec(
        ProviderType.OPENAI,
        new ModelDescriptor(
            "provider",
            "model",
            "model",
            Set.of(ModelInputModality.TEXT, ModelInputModality.IMAGE),
            true,
            true,
            false,
            false),
        new ModelVariant("v1", null, PromptCacheRetention.NONE, null),
        1024,
        "system",
        List.of(),
        List.of());
  }

  private static Entry launchEntry(PathBuilder builder, String text) {
    var identity = identity("local", builder.settings.agentId());
    return new Entry(
        UUID.randomUUID(),
        SESSION_ID,
        UUID.randomUUID(),
        NativeLaunchPayload.execution(
            identity, builder.settings, builder.threadId, List.of(AgentMessage.user(text))),
        Instant.EPOCH);
  }

  private static TurnIdentity identity(String driver, UUID agentId) {
    return new TurnIdentity(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        new TurnIdentity.AgentRef(agentId, UUID.randomUUID(), driver),
        null,
        List.of(),
        0);
  }

  private static final class PathBuilder {
    final BranchSettings settings;
    final UUID threadId = UUID.randomUUID();
    final List<Entry> entries = new ArrayList<>();

    PathBuilder(BranchSettings settings) {
      this.settings = settings;
      entries.add(
          new Entry(UUID.randomUUID(), SESSION_ID, null, new RootPayload(settings), Instant.EPOCH));
    }

    void add(EntryPayload payload) {
      addWithId(UUID.randomUUID(), payload);
    }

    void addWithId(UUID id, EntryPayload payload) {
      entries.add(new Entry(id, SESSION_ID, entries.getLast().id(), payload, Instant.EPOCH));
    }

    EntryPath path() {
      return new EntryPath(entries);
    }
  }
}
