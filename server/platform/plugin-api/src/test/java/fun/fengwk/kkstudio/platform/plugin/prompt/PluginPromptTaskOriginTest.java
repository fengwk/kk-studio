package fun.fengwk.kkstudio.platform.plugin.prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class PluginPromptTaskOriginTest {

  private static final UUID NODE_ID = new UUID(0, 1);
  private static final UUID REQUEST_ID = new UUID(0, 2);

  /** Both IDs identify the accepted Canvas Function operation. */
  @Test
  void keepsNodeAndRequestIdentity() {
    PluginPromptTaskOrigin origin = new PluginPromptTaskOrigin(NODE_ID, REQUEST_ID);

    assertEquals(NODE_ID, origin.nodeId());
    assertEquals(REQUEST_ID, origin.requestId());
  }

  /** An operation must identify the node it belongs to. */
  @Test
  void rejectsMissingNodeId() {
    assertThrows(NullPointerException.class, () -> new PluginPromptTaskOrigin(null, REQUEST_ID));
  }

  /** The node alone does not identify a particular request. */
  @Test
  void rejectsMissingRequestId() {
    assertThrows(NullPointerException.class, () -> new PluginPromptTaskOrigin(NODE_ID, null));
  }
}
