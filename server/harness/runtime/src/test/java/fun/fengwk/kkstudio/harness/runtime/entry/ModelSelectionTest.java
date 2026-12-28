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
    String modelRef = "00000000-0000-0000-0000-000000000002";
    String groupRef = "00000000-0000-0000-0000-000000000003";
    ModelSelection selection = ModelSelection.model(modelRef, "default");
    assertEquals(modelRef, selection.modelRef());
    assertEquals("default", selection.variant());

    ModelSelection group = new ModelSelection(groupRef, null);
    assertEquals(groupRef, group.modelRef());
    assertNull(group.variant());
  }

  @Test
  void rejectsInvalidReferences() {
    assertThrows(NullPointerException.class, () -> new ModelSelection(null, "variant"));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(" ", "variant"));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection(" model", "variant"));
    assertThrows(IllegalArgumentException.class, () -> new ModelSelection("model", "variant "));
    assertThrows(
        IllegalArgumentException.class, () -> new ModelSelection("p".repeat(129), "variant"));
  }
}
