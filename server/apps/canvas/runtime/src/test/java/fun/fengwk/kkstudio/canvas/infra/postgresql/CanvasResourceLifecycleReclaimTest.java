package fun.fengwk.kkstudio.canvas.infra.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.canvas.CanvasFunctionResourcePin;
import fun.fengwk.kkstudio.canvas.CanvasResource;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 批量释放前的 Blob 预测必须与随后逐条回收的结果一致，否则漏锁的 Blob 会破坏统一锁序。 */
class CanvasResourceLifecycleReclaimTest {

  private static final UUID CANVAS = UUID.randomUUID();

  private final PostgresqlCanvasResourceRepository resources =
      mock(PostgresqlCanvasResourceRepository.class);
  private final PostgresqlCanvasFunctionResourcePinRepository pins =
      mock(PostgresqlCanvasFunctionResourcePinRepository.class);
  private final CanvasResourceLifecycle lifecycle =
      new CanvasResourceLifecycle(resources, pins, mock(CanvasBlobReleaser.class));

  /** 两个 Run 共享的资源只有在两个 pin 都释放时才可回收；仍被其他 Run pin 或仍挂接的资源不参与锁定。 */
  @Test
  void countsAllReleasedPinsTogetherAndSkipsHeldResources() {
    CanvasResource shared = resource(null, 2);
    CanvasResource pinnedElsewhere = resource(null, 2);
    CanvasResource owned = resource(UUID.randomUUID(), 1);
    CanvasResource disowned = resource(UUID.randomUUID(), 1);

    Set<UUID> blobIds =
        lifecycle.reclaimableBlobIds(
            CANVAS,
            List.of(pin(shared), pin(shared), pin(pinnedElsewhere), pin(owned), pin(disowned)),
            List.of(disowned.id()));

    assertEquals(Set.of(shared.blobId(), disowned.blobId()), blobIds);
  }

  private CanvasResource resource(UUID owner, int pinCount) {
    CanvasResource resource =
        new CanvasResource(
            UUID.randomUUID(),
            CANVAS,
            owner,
            owner == null ? null : 0,
            UUID.randomUUID(),
            "a.png",
            null,
            Instant.EPOCH);
    when(resources.findById(CANVAS, resource.id())).thenReturn(Optional.of(resource));
    when(pins.countByResource(CANVAS, resource.id())).thenReturn(pinCount);
    return resource;
  }

  private static CanvasFunctionResourcePin pin(CanvasResource resource) {
    return new CanvasFunctionResourcePin(
        CANVAS,
        UUID.randomUUID(),
        UUID.randomUUID(),
        resource.id(),
        CanvasFunctionResourcePin.Role.INPUT);
  }
}
