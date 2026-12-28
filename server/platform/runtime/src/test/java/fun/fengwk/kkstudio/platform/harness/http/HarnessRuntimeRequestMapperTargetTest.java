package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapperTestSupport.idText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessThreadCompactDTO;

class HarnessRuntimeRequestMapperTargetTest {

  @Test
  void mapperAcceptsExactlyOneCanonicalIdleOrActiveTarget() {
    var idle =
        HarnessRuntimeRequestMapper.toManualCompactionTarget(
            idText(1), new HarnessThreadCompactDTO(idText(2), null));
    assertEquals(idText(1), idle.threadId().toString());
    assertEquals(idText(2), idle.expectedHeadEntryId().toString());
    assertNull(idle.controlId());

    var active =
        HarnessRuntimeRequestMapper.toManualCompactionTarget(
            idText(1), new HarnessThreadCompactDTO(null, idText(3)));
    assertEquals(idText(3), active.controlId().toString());
    assertNull(active.expectedHeadEntryId());
  }

  @Test
  void mapperRejectsMissingBothOrMalformedTarget() {
    assertThrows(
        DomainException.class,
        () ->
            HarnessRuntimeRequestMapper.toManualCompactionTarget(
                idText(1), new HarnessThreadCompactDTO(null, null)));
    assertThrows(
        DomainException.class,
        () ->
            HarnessRuntimeRequestMapper.toManualCompactionTarget(
                idText(1), new HarnessThreadCompactDTO(idText(2), idText(3))));
    assertThrows(
        DomainException.class,
        () ->
            HarnessRuntimeRequestMapper.toManualCompactionTarget(
                idText(1), new HarnessThreadCompactDTO("not-a-uuid", null)));
  }
}
