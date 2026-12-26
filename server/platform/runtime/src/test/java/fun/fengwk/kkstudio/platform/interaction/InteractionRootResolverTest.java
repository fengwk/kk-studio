package fun.fengwk.kkstudio.platform.interaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;

import java.util.Optional;
import java.util.UUID;

/** 统一交互窄共用根解析 {@link InteractionRootResolver} 的单元测试。 */
class InteractionRootResolverTest {

  private static UUID id(long value) {
    return new UUID(0L, value);
  }

  private HarnessRuntime runtime;
  private InteractionRootResolver resolver;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {

    runtime = mock(HarnessRuntime.class);

    resolver = new InteractionRootResolver(runtime);
  }

  /** 测试意图：真实根只取 head-to-root 链末位——根自身即末位，后代取祖先链末位，来源自身与中间父节点都不被当作根。 */
  @Test
  void requireRootIdReturnsChainTailForRootAndDescendant() {
    when(runtime.findRootThreadId(id(1))).thenReturn(Optional.of(id(1)));
    when(runtime.findRootThreadId(id(2))).thenReturn(Optional.of(id(1)));

    assertEquals(id(1), resolver.requireRootId(id(1)));
    assertEquals(id(1), resolver.requireRootId(id(2)));
  }

  /** 测试意图：Thread 不存在（空链）时显式抛 not-found，绝不静默回退为自身。 */
  @Test
  void requireRootIdFailsExplicitlyWhenThreadDoesNotExist() {
    when(runtime.findRootThreadId(id(9))).thenReturn(Optional.empty());

    DomainException error =
        assertThrows(DomainException.class, () -> resolver.requireRootId(id(9)));
    assertEquals(DomainErrorCode.NOT_FOUND, error.code());
    assertEquals("thread", error.resource());
    assertEquals("thread " + id(9) + " does not exist", error.getMessage());
  }

  /** 测试意图：null threadId 直接 NPE。 */
  @Test
  void requireRootIdRejectsNullThread() {
    assertThrows(NullPointerException.class, () -> resolver.requireRootId(null));
  }
}
