package fun.fengwk.kkstudio.web.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

class ThreadTreeEventPublisherTest {
  private static final UUID ACTOR_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
  private static final UUID OTHER_ACTOR_ID =
      UUID.fromString("22222222-2222-2222-2222-222222222222");
  private static final UUID ROOT = UUID.fromString("33333333-3333-3333-3333-333333333333");
  private static final StudioPrincipal ACTOR =
      new StudioPrincipal(ACTOR_ID, "owner", StudioRole.USER);
  private static final StudioPrincipal OTHER_ACTOR =
      new StudioPrincipal(OTHER_ACTOR_ID, "member", StudioRole.USER);

  @Test
  void resumingFromARecordedCursorEmitsCompleteNodeUpsertsAndRemovals() {
    HarnessThreadService threads = mock(HarnessThreadService.class);
    when(threads.getTree(ACTOR, ROOT))
        .thenReturn(List.of(node("root", 4), node("child", 7)))
        .thenReturn(List.of(node("root", 5), node("added", 1)));
    ThreadTreeEventPublisher publisher = newPublisher(threads);

    ThreadTreeEventPublisher.Initial baseline = publisher.initialize(ACTOR, ROOT, null);
    ThreadTreeEventPublisher.Initial resumed = publisher.initialize(ACTOR, ROOT, baseline.cursor());

    assertFalse(baseline.resync());
    assertEquals(64, baseline.cursor().length());
    assertTrue(baseline.cursor().matches("[0-9a-f]{64}"));
    assertFalse(resumed.resync());
    assertEquals(baseline.cursor(), resumed.delta().fromCursor());
    assertEquals("root", resumed.delta().nodes().getFirst().getThreadId());
    assertEquals(5, resumed.delta().nodes().getFirst().getVersion());
    assertEquals("added", resumed.delta().nodes().get(1).getThreadId());
    assertEquals(List.of("child"), resumed.delta().removedThreadIds());
  }

  @Test
  void cursorIsStableForTheCompleteSnapshotAndActorScoped() {
    HarnessThreadService threads = mock(HarnessThreadService.class);
    when(threads.getTree(ACTOR, ROOT)).thenReturn(List.of(node("root", 1)));
    when(threads.getTree(OTHER_ACTOR, ROOT)).thenReturn(List.of(node("root", 2)));
    ThreadTreeEventPublisher publisher = newPublisher(threads);

    ThreadTreeEventPublisher.Initial original = publisher.initialize(ACTOR, ROOT, null);
    ThreadTreeEventPublisher.Initial same = publisher.initialize(ACTOR, ROOT, original.cursor());
    ThreadTreeEventPublisher.Initial otherActor =
        publisher.initialize(OTHER_ACTOR, ROOT, original.cursor());

    assertEquals(original.cursor(), same.cursor());
    assertFalse(same.resync());
    assertTrue(otherActor.resync());
  }

  @Test
  void explicitRefreshReturnsCurrentBaselineEvenWhenUnchanged() {
    HarnessThreadService threads = mock(HarnessThreadService.class);
    when(threads.getTree(ACTOR, ROOT)).thenReturn(List.of(node("root", 6)));
    ThreadTreeEventPublisher publisher = newPublisher(threads);
    ThreadTreeEventPublisher.Initial initial = publisher.initialize(ACTOR, ROOT, null);
    ThreadTreeEventPublisher.State state =
        publisher.state(ACTOR, ROOT, initial.cursor(), initial.current());

    ThreadTreeEventPublisher.Snapshot refreshed = publisher.refresh(state);

    assertEquals(initial.cursor(), refreshed.cursor());
    assertEquals(initial.current(), refreshed.nodes());
  }

  @Test
  void unchangedSnapshotProducesNoDelta() {
    HarnessThreadService threads = mock(HarnessThreadService.class);
    when(threads.getTree(ACTOR, ROOT)).thenReturn(List.of(node("root", 3)));
    ThreadTreeEventPublisher publisher = newPublisher(threads);
    ThreadTreeEventPublisher.Initial initial = publisher.initialize(ACTOR, ROOT, null);
    ThreadTreeEventPublisher.State state =
        publisher.state(ACTOR, ROOT, initial.cursor(), initial.current());

    ThreadTreeEventPublisher.Advance advance = publisher.advance(state);

    assertFalse(advance.resync());
    assertNull(advance.delta());
  }

  private static ThreadTreeEventPublisher newPublisher(HarnessThreadService threads) {
    return new ThreadTreeEventPublisher(threads, JsonMapper.builder().build());
  }

  private static HarnessThreadTreeNodeDTO node(String id, long version) {
    HarnessThreadTreeNodeDTO node = new HarnessThreadTreeNodeDTO();
    node.setThreadId(id);
    node.setHeadEntryId("head-" + version);
    node.setVersion(version);
    node.setName(id);
    node.setUpdatedAt(Instant.EPOCH.plusSeconds(version));
    return node;
  }
}
