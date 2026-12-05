package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Visible Session ledger entries in append order; a null cursor marks the last page. */
@Data
public class HarnessSessionEntryPageDTO {
  private List<HarnessSessionEntryDTO> items;

  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String nextCursor;
}
