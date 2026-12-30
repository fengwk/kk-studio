package fun.fengwk.kkstudio.studio.workbench;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record TabDTO(
    String id, @Nullable String title, int position, ObjectNode layout, String version) {}
