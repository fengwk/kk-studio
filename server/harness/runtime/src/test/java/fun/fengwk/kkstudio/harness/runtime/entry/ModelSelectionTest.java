package fun.fengwk.kkstudio.harness.runtime.entry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;

/** ModelSelection 的稳定资产引用、可选 variant、canonical 和长度边界。 */
class ModelSelectionTest {

  @Test
  void keepsCanonicalReferences() {
    Long modelRef = 2L;
    Long groupRef = 3L;
    ModelSelection selection = ModelSelection.model(modelRef, "default");
    assertEquals(modelRef, selection.modelRef());
    assertEquals("default", selection.variant());

    ModelSelection group = new ModelSelection(groupRef, null);
    assertEquals(groupRef, group.modelRef());
    assertNull(group.variant());
  }

  @Test
  void rejectsInvalidReferences() {
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(null, "variant"));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(0L, "variant"));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(-1L, "variant"));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(2L, "variant "));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(2L, "p".repeat(129)));
  }
}
