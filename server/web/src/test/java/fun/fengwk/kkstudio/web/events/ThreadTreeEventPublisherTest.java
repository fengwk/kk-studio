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
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadTreeNodeDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.time.Instant;
import java.util.List;

class ThreadTreeEventPublisherTest {
  private static final Long ACTOR_ID = 18764998447377L;
  private static final Long OTHER_ACTOR_ID = 37529996894754L;
  private static final Long ROOT = 56294995342131L;
  private static final StudioPrincipal ACTOR = new StudioPrincipal(ACTOR_ID, StudioRole.USER);
  private static final StudioPrincipal OTHER_ACTOR =
      new StudioPrincipal(OTHER_ACTOR_ID, StudioRole.USER);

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
    assertEquals(5L, resumed.delta().nodes().getFirst().getUpdatedAt().getEpochSecond());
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

    assertNull(publisher.advance(state));
  }

  private static ThreadTreeEventPublisher newPublisher(HarnessThreadService threads) {
    return new ThreadTreeEventPublisher(threads, JsonMapper.builder().build());
  }

  private static HarnessThreadTreeNodeDTO node(String id, long updatedOffset) {
    HarnessThreadTreeNodeDTO node = new HarnessThreadTreeNodeDTO();
    node.setThreadId(id);
    node.setName(id);
    node.setUpdatedAt(Instant.EPOCH.plusSeconds(updatedOffset));
    return node;
  }
}
