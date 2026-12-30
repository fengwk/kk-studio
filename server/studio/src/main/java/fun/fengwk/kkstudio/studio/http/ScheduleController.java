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
import fun.fengwk.kkstudio.studio.ScheduleDispatcher;
import fun.fengwk.kkstudio.studio.Schedules;
import fun.fengwk.kkstudio.studio.SpaceInput;
import fun.fengwk.kkstudio.studio.dto.ScheduleDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleDraftDTO;
import fun.fengwk.kkstudio.studio.dto.SchedulePatchDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleRunDTO;
import fun.fengwk.kkstudio.studio.dto.ScheduleRunPageDTO;

import java.util.List;

@RestController
@RequestMapping("/api/schedules")
public class ScheduleController {
  private final Schedules schedules;
  private final ScheduleDispatcher dispatcher;

  public ScheduleController(Schedules schedules, ScheduleDispatcher dispatcher) {
    this.schedules = schedules;
    this.dispatcher = dispatcher;
  }

  @GetMapping
  public List<ScheduleDTO> list(StudioPrincipal actor) {
    return schedules.list(actor.userId());
  }

  @PostMapping
  public ScheduleDTO create(
      StudioPrincipal actor,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ScheduleDraftDTO request) {
    return schedules.create(actor.userId(), SpaceInput.uuid(key), request);
  }

  @PatchMapping("/{id}")
  public ScheduleDTO patch(
      StudioPrincipal actor, @PathVariable Long id, @RequestBody SchedulePatchDTO request) {
    return schedules.patch(actor.userId(), id, request);
  }

  @DeleteMapping("/{id}")
  public void delete(
      StudioPrincipal actor, @PathVariable Long id, @RequestParam String expectedVersion) {
    schedules.delete(actor.userId(), id, SpaceInput.version(expectedVersion));
  }

  @GetMapping("/{id}/runs")
  public ScheduleRunPageDTO runs(
      StudioPrincipal actor, @PathVariable Long id, @RequestParam(required = false) String before) {
    return schedules.runs(actor.userId(), id, before);
  }

  @PostMapping("/{id}/runs")
  public ScheduleRunDTO run(
      StudioPrincipal actor, @PathVariable Long id, @RequestHeader("Idempotency-Key") String key) {
    return dispatcher.run(actor.userId(), id, SpaceInput.uuid(key));
  }
}
