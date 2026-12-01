package fun.fengwk.kkstudio.ide.gateway;

/** Test-only access to package-private ticket-store diagnostics from view-package tests. */
public final class IdeBootstrapTicketTestAccess {

  private IdeBootstrapTicketTestAccess() {}

  public static int pendingCount(IdeBootstrapTicketService service) {
    return service.pendingCount();
  }
}
