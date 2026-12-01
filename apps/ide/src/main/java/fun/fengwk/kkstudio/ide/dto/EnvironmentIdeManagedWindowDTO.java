package fun.fengwk.kkstudio.ide.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;

/** 已证明属于当前账号的受管 IDE 窗口；不包含可用于连接或操作窗口的字段。 */
public record EnvironmentIdeManagedWindowDTO(
    String viewId,
    @JsonInclude(JsonInclude.Include.ALWAYS) @Nullable String directoryName,
    EnvironmentIdeViewState state,
    boolean releaseDeferred) {}
