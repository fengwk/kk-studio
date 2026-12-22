package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.model.HarnessJson;

class AgentNameReferenceTest {
  @Test
  void builtinAndLocalReferencesRoundTripWithoutAmbiguousNames() {
    for (var reference :
        new AgentNameReference[] {
          new AgentNameReference("pi", null),
          new AgentNameReference("pi", "archlinux"),
          new AgentNameReference("pi", "mi-ubuntu")
        }) {
      assertThat(AgentNameReference.parse(reference.portable())).isEqualTo(reference);
      assertThat(AgentNameReference.fromKey(reference.key())).isEqualTo(reference);
      assertThat(HarnessJson.STRICT_DECIMAL.<JsonNode>valueToTree(reference.portableValue()))
          .isEqualTo(reference.portable());
    }
    assertThat(new AgentNameReference("pi", null).key())
        .isNotEqualTo(new AgentNameReference("pi", "archlinux").key());
  }

  @Test
  void rejectsMalformedReferencesWithoutIncludingInputValues() {
    for (String json :
        new String[] {
          "null",
          "[]",
          "{}",
          "{\"name\":\"pi\"}",
          "{\"name\":\"pi\",\"environment\":3}",
          "{\"name\":\"pi\",\"environment\":\"host\",\"extra\":true}"
        }) {
      assertThatThrownBy(() -> AgentNameReference.parse(HarnessJson.STRICT_DECIMAL.readTree(json)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (String name : new String[] {"", " ", " pi", "pi/host", "a".repeat(65)}) {
      assertThatThrownBy(() -> new AgentNameReference(name, null))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (String environment : new String[] {"", " ", " host", "host/path"}) {
      assertThatThrownBy(() -> new AgentNameReference("pi", environment))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
