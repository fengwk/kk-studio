package fun.fengwk.kkstudio.platform.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

class ExecutionSessionHistoryTest {
  @Test
  void fixedHeadExcludesEntriesAppendedAfterCapture() {
    UUID session = UUID.randomUUID();
    Entry root =
        new Entry(UUID.randomUUID(), session, null, new RootPayload(settings()), Instant.EPOCH);
    Entry captured =
        new Entry(
            UUID.randomUUID(),
            session,
            root.id(),
            new MessagePayload(AgentMessage.user("before"), null, null),
            Instant.EPOCH.plusSeconds(1));
    Entry later =
        new Entry(
            UUID.randomUUID(),
            session,
            captured.id(),
            new MessagePayload(AgentMessage.user("after"), null, null),
            Instant.EPOCH.plusSeconds(2));

    assertThat(ExecutionSessionHistory.prefixAtHead(List.of(root, captured, later), captured.id()))
        .containsExactly(root, captured);
    assertThatThrownBy(
            () -> ExecutionSessionHistory.prefixAtHead(List.of(root, later), captured.id()))
        .isInstanceOf(IllegalStateException.class);
  }

  private static BranchSettings settings() {
    return new BranchSettings(
        UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
        new ExecutionSelection("local", "{}"));
  }
}
