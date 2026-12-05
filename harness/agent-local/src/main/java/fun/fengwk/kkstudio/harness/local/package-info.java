/**
 * Local Agent turn planning and host reconciliation. The Worker performs host I/O outside the
 * Harness transaction; its journal port owns the atomic commit boundary before each ACK.
 */
package fun.fengwk.kkstudio.harness.local;
