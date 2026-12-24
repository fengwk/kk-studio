package fun.fengwk.kkstudio.chatspace.http;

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

import fun.fengwk.kkstudio.chatspace.ChatSpaceInput;
import fun.fengwk.kkstudio.chatspace.ChatSpaceScheduleDispatcher;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSchedules;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePatchDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePreviewDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSchedulePreviewRequestDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunPageDTO;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/chat-spaces/{spaceId}/schedules")
public class ChatSpaceScheduleController {
  private final ChatSpaceSchedules schedules;
  private final ChatSpaceScheduleDispatcher dispatcher;

  public ChatSpaceScheduleController(
      ChatSpaceSchedules schedules, ChatSpaceScheduleDispatcher dispatcher) {
    this.schedules = schedules;
    this.dispatcher = dispatcher;
  }

  @GetMapping
  public List<ChatSpaceScheduleDTO> list(StudioPrincipal actor, @PathVariable UUID spaceId) {
    return schedules.list(actor.userId(), spaceId);
  }

  @PostMapping("/preview")
  public ChatSpaceSchedulePreviewDTO preview(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @RequestBody ChatSpaceSchedulePreviewRequestDTO request) {
    return new ChatSpaceSchedulePreviewDTO(
        schedules.preview(actor.userId(), spaceId, request.trigger(), request.timeZone()));
  }

  @PostMapping
  public ChatSpaceScheduleDTO create(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody ChatSpaceScheduleDraftDTO request) {
    return schedules.create(actor.userId(), spaceId, ChatSpaceInput.uuid(key), request);
  }

  @PatchMapping("/{id}")
  public ChatSpaceScheduleDTO patch(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestBody ChatSpaceSchedulePatchDTO request) {
    return schedules.patch(actor.userId(), spaceId, id, request);
  }

  @DeleteMapping("/{id}")
  public void delete(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestParam String expectedVersion) {
    schedules.delete(actor.userId(), spaceId, id, ChatSpaceInput.version(expectedVersion));
  }

  @GetMapping("/{id}/runs")
  public ChatSpaceScheduleRunPageDTO runs(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestParam(required = false) String before) {
    return schedules.runs(actor.userId(), spaceId, id, before);
  }

  @PostMapping("/{id}/runs")
  public ChatSpaceScheduleRunDTO run(
      StudioPrincipal actor,
      @PathVariable UUID spaceId,
      @PathVariable UUID id,
      @RequestHeader("Idempotency-Key") String key) {
    return dispatcher.run(actor.userId(), spaceId, id, ChatSpaceInput.uuid(key));
  }
}
