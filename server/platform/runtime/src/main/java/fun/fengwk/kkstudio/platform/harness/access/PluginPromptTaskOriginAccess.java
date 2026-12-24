package fun.fengwk.kkstudio.platform.harness.access;

import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTaskOrigin;

import java.util.UUID;

/** Canvas-backed authority operations for an accepted plugin prompt task origin. */
public interface PluginPromptTaskOriginAccess {

  UUID actor(PluginPromptTaskOrigin origin);

  PluginPromptTaskOriginBinding activeBinding(PluginPromptTaskOrigin origin);

  PluginPromptTaskOriginBinding lockActiveBinding(PluginPromptTaskOrigin origin);

  UUID lockAcceptedActor(PluginPromptTaskOrigin origin);
}
