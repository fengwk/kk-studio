package fun.fengwk.kkstudio.platform.harness.http;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSessionEntryPageDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessSystemSectionDTO;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog;
import fun.fengwk.kkstudio.platform.harness.response.HarnessRuntimeResponseMapper;
import fun.fengwk.kkstudio.platform.harness.thread.SystemSectionService;

import java.util.List;
import java.util.UUID;

/**
 * Authorizes Session history/export reads before exposing the same projection as Thread snapshots.
 */
@RestController
@RequestMapping("/api/harness/sessions/{sessionId}/entries")
public class HarnessSessionHistoryController {
  private final HarnessRuntime runtime;
  private final HarnessVisibility visibility;
  private final SystemSectionService sections;
  private final HarnessResponseCatalog catalog;

  public HarnessSessionHistoryController(
      HarnessRuntime runtime,
      HarnessVisibility visibility,
      SystemSectionService sections,
      HarnessResponseCatalog catalog) {
    this.sections = sections;
    this.runtime = runtime;
    this.visibility = visibility;
    this.catalog = catalog;
  }

  @GetMapping("/{entryId}/system/{section}")
  public HarnessSystemSectionDTO systemSection(
      @PathVariable UUID sessionId,
      @PathVariable UUID entryId,
      @PathVariable String section,
      StudioPrincipal principal) {
    return sections.read(principal, sessionId, entryId, section);
  }

  @GetMapping
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public HarnessSessionEntryPageDTO listEntries(
      @PathVariable UUID sessionId,
      @RequestParam(required = false) UUID cursor,
      @RequestParam(defaultValue = "100") int limit,
      StudioPrincipal principal) {
    visibility.requireSession(principal, sessionId);
    if (limit < 1 || limit > 200) {
      throw DomainException.validation("limit", "limit must be between 1 and 200");
    }
    var page = runtime.listSessionEntryPage(sessionId, cursor, limit);
    var lookup = catalog.lookup(List.of(), page.entries(), List.of(), List.of());
    var dto = new HarnessSessionEntryPageDTO();
    dto.setItems(
        page.entries().stream()
            .map(entry -> HarnessRuntimeResponseMapper.toEntryDto(entry, null, lookup))
            .toList());
    dto.setNextCursor(page.hasMore() ? page.entries().getLast().id().toString() : null);
    return dto;
  }
}
