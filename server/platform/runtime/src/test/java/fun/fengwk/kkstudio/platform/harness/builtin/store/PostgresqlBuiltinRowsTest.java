package fun.fengwk.kkstudio.platform.harness.builtin.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupProgress;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.HashSet;
import java.util.Set;

/** {@code builtin_model_invocation.group_execution} 只存成员游标与当前成员重试次数。 */
class PostgresqlBuiltinRowsTest {

  @Test
  void groupExecutionJsonContainsOnlyMemberCursorAndAttempts() {
    ModelGroupProgress progress = new ModelGroupProgress(1, 2);
    String json = PostgresqlBuiltinRows.JSON.write(progress, "groupExecution");
    var node = HarnessJson.STRICT_DECIMAL.readTree(json);

    Set<String> fields = new HashSet<>();
    node.propertyNames().forEach(fields::add);
    assertEquals(Set.of("memberIndex", "memberAttempts"), fields);
    assertEquals(1, node.path("memberIndex").asInt());
    assertEquals(2, node.path("memberAttempts").asInt());
    assertEquals(
        progress,
        PostgresqlBuiltinRows.JSON.read(json, ModelGroupProgress.class, "groupExecution"));
  }
}
