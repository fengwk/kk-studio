package fun.fengwk.kkstudio.chatspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTrigger;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerFrequency;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;
import fun.fengwk.kkstudio.common.json.StrictJson;

class ScheduleTriggerStorageContractTest {

  @Test
  void inputDtoKeepsMissingCatchUpNullAndAcceptanceAloneAppliesDefault() {
    var omitted =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.DAILY,
            null,
            "09:00",
            null,
            null,
            null,
            null);
    assertNull(omitted.catchUpMinutes());

    ScheduleTrigger acceptedDefault = ScheduleMappings.acceptTrigger(omitted);
    assertEquals(10, acceptedDefault.catchUpMinutes());

    var explicitZero =
        new ScheduleTriggerDTO(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.DAILY,
            null,
            "09:00",
            null,
            null,
            null,
            0);
    assertEquals(0, explicitZero.catchUpMinutes());
    assertEquals(0, ScheduleMappings.acceptTrigger(explicitZero).catchUpMinutes());
  }

  @Test
  void storedTriggerRequiresExplicitCatchUpMinutesAndPreservesZero() {
    var zero =
        new ScheduleTrigger(
            ScheduleTriggerType.REPEAT,
            ScheduleTriggerFrequency.CRON,
            null,
            null,
            null,
            null,
            "* * * * *",
            0);
    String json = StrictJson.standard().write(zero, "schedule trigger");
    assertEquals(zero, StrictJson.standard().read(json, ScheduleTrigger.class, "schedule trigger"));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            StrictJson.standard()
                .read(
                    "{\"type\":\"REPEAT\",\"frequency\":\"CRON\",\"localDate\":null,\"time\":null,"
                        + "\"weekday\":null,\"minute\":null,\"cron\":\"* * * * *\"}",
                    ScheduleTrigger.class,
                    "schedule trigger"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            StrictJson.standard()
                .read(
                    "{\"type\":\"REPEAT\",\"frequency\":\"CRON\",\"localDate\":null,\"time\":null,"
                        + "\"weekday\":null,\"minute\":null,\"cron\":\"* * * * *\",\"catchUpMinutes\":null}",
                    ScheduleTrigger.class,
                    "schedule trigger"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            StrictJson.standard()
                .read(
                    "{\"type\":\"REPEAT\",\"frequency\":\"CRON\",\"localDate\":null,\"time\":null,"
                        + "\"weekday\":null,\"minute\":null,\"cron\":\"* * * * *\",\"catchUpMinutes\":0,\"extra\":1}",
                    ScheduleTrigger.class,
                    "schedule trigger"));
  }
}
