package fun.fengwk.kkstudio.studio.http;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.studio.ChatSpaceInput;
import fun.fengwk.kkstudio.studio.ChatSpaceScheduleDispatcher;
import fun.fengwk.kkstudio.studio.ChatSpaceSchedules;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.studio.dto.ChatSpaceScheduleRunPageDTO;

import java.util.List;

@RestController
@RequestMapping("/api/schedules")
public class ChatSpaceScheduleController {
  private final ChatSpaceSchedules schedules;
  private final ChatSpaceScheduleDispatcher dispatcher;

  public ChatSpaceScheduleController(
      ChatSpaceSchedules schedules, ChatSpaceScheduleDispatcher dispatcher) {
    this.schedules = schedules;
    this.dispatcher = dispatcher;
  }

  @GetMapping
  public List<ChatSpaceScheduleDTO> list(StudioPrincipal actor) {
    return schedules.list(actor.userId());
  }

  @PostMapping
  public ChatSpaceScheduleDTO create(
      StudioPrincipal actor,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceScheduleDraftDTO request) {
    return schedules.create(actor.userId(), ChatSpaceInput.uuid(key), request);
  }

  @PatchMapping("/{id}")
  public ChatSpaceScheduleDTO patch(
      StudioPrincipal actor,
      @PathVariable Long id,
      @RequestBody ChatSpaceSchedulePatchDTO request) {
    return schedules.patch(actor.userId(), id, request);
  }

  @DeleteMapping("/{id}")
  public void delete(
      StudioPrincipal actor, @PathVariable Long id, @RequestParam String expectedVersion) {
    schedules.delete(actor.userId(), id, ChatSpaceInput.version(expectedVersion));
  }

  @GetMapping("/{id}/runs")
  public ChatSpaceScheduleRunPageDTO runs(
      StudioPrincipal actor, @PathVariable Long id, @RequestParam(required = false) String before) {
    return schedules.runs(actor.userId(), id, before);
  }

  @PostMapping("/{id}/runs")
  public ChatSpaceScheduleRunDTO run(
      StudioPrincipal actor, @PathVariable Long id, @RequestHeader("Idempotency-Key") String key) {
    return dispatcher.run(actor.userId(), id, ChatSpaceInput.uuid(key));
  }
}
