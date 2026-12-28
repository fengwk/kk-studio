package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapperTestSupport.id;
import static fun.fengwk.kkstudio.platform.harness.http.HarnessRuntimeRequestMapperTestSupport.idText;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessModelOverrideDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessTurnSubmissionDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;

import java.util.List;
import java.util.UUID;

class HarnessRuntimeRequestMapperCommandTest {

  private static final UUID MODEL_ID = UUID.fromString("00000000-0000-0000-0000-000000000201");

  @Test
  void mapsNewTurnStartWithRequiredHeadAndAgent() {
    HarnessTurnSubmissionDTO request =
        new HarnessTurnSubmissionDTO(
            idText(3),
            idText(4),
            new HarnessModelOverrideDTO.BuiltinDTO(MODEL_ID.toString(), "default"),
            null,
            List.of(new HarnessUserMessageContentDTO.TextDTO("start")));

    var mapped = HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), request);

    assertEquals(id(1), mapped.threadId());
    assertEquals(id(2), mapped.key());
    assertEquals(id(3), mapped.expectedHeadEntryId());
    assertEquals(id(4), mapped.agentId());
    assertNull(mapped.controlId());
    assertEquals(BuiltinExecution.of(MODEL_ID, "default"), mapped.modelOverride());
    assertEquals(
        "start",
        assertInstanceOf(TextMessageContent.class, mapped.message().contents().getFirst()).text());
  }

  @Test
  void mapsAppendToSpecifiedTurnWithoutStartOnlyFields() {
    HarnessTurnSubmissionDTO request =
        new HarnessTurnSubmissionDTO(
            null,
            null,
            null,
            idText(5),
            List.of(new HarnessUserMessageContentDTO.TextDTO("append")));

    var mapped = HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), request);

    assertEquals(id(5), mapped.controlId());
    assertNull(mapped.expectedHeadEntryId());
    assertNull(mapped.agentId());
    assertNull(mapped.modelOverride());
    assertEquals(id(2), mapped.key());
  }

  /** Old open settings parsing had no Local request contract; the union keeps this partial. */
  @Test
  void mapsLocalOverrideFieldsWithoutAddingDefaults() {
    HarnessTurnSubmissionDTO request =
        new HarnessTurnSubmissionDTO(
            idText(3),
            idText(4),
            new HarnessModelOverrideDTO.LocalDTO(null, "high"),
            null,
            List.of(new HarnessUserMessageContentDTO.TextDTO("start")));

    var mapped = HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), request);

    assertEquals(new ExecutionSelection("local", "{\"effort\":\"high\"}"), mapped.modelOverride());
  }

  @Test
  void rejectsBlankOrEmptyOverrideAndRejectsOverridesOnAppend() {
    for (HarnessModelOverrideDTO.LocalDTO override :
        List.of(
            new HarnessModelOverrideDTO.LocalDTO(null, null),
            new HarnessModelOverrideDTO.LocalDTO(" ", null),
            new HarnessModelOverrideDTO.LocalDTO(null, "\t"))) {
      HarnessTurnSubmissionDTO invalid =
          new HarnessTurnSubmissionDTO(
              idText(3),
              idText(4),
              override,
              null,
              List.of(new HarnessUserMessageContentDTO.TextDTO("start")));
      assertThrows(
          DomainException.class,
          () -> HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), invalid));
    }

    HarnessTurnSubmissionDTO append =
        new HarnessTurnSubmissionDTO(
            null,
            null,
            new HarnessModelOverrideDTO.LocalDTO("model", null),
            idText(5),
            List.of(new HarnessUserMessageContentDTO.TextDTO("append")));
    assertThrows(
        DomainException.class,
        () -> HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), append));
  }

  @Test
  void rejectsMissingRequiredStartFieldsAndMixedAppendShape() {
    HarnessTurnSubmissionDTO missingStart =
        new HarnessTurnSubmissionDTO(
            null,
            idText(4),
            null,
            null,
            List.of(new HarnessUserMessageContentDTO.TextDTO("start")));
    assertThrows(
        DomainException.class,
        () -> HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), missingStart));

    HarnessTurnSubmissionDTO mixedAppend =
        new HarnessTurnSubmissionDTO(
            idText(3),
            null,
            null,
            idText(5),
            List.of(new HarnessUserMessageContentDTO.TextDTO("append")));
    assertThrows(
        DomainException.class,
        () -> HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), mixedAppend));

    HarnessTurnSubmissionDTO emptyContents =
        new HarnessTurnSubmissionDTO(idText(3), idText(4), null, null, List.of());
    assertThrows(
        DomainException.class,
        () -> HarnessRuntimeRequestMapper.toTurnSubmission(idText(1), idText(2), emptyContents));
  }
}
