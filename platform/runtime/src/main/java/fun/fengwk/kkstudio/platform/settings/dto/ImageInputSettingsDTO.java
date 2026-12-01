package fun.fengwk.kkstudio.platform.settings.dto;

/** Image input settings exposed to authenticated Composer clients. */
public record ImageInputSettingsDTO(String imageTier, int maxImagesPerRequest) {}
