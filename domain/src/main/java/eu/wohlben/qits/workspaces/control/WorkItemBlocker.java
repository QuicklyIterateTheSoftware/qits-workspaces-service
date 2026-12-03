package eu.wohlben.qits.workspaces.control;

/**
 * Blocks a work item in qits-projects with a stated reason (qits-3007): what the scheduler does
 * when an agent's workspaces keep failing to provision and it stops requeuing the agent. The
 * reason lands on the item's thread. Shipped as {@code wiring/HttpWorkItemBlocker} → {@code POST
 * /projects/api/work/{id}/blocked}, falling back to a comment where qits-projects does not yet let
 * this service block.
 */
public interface WorkItemBlocker {

  /** How the reason reached the item. */
  enum Outcome {
    /** The item is blocked, and the reason is on its thread. */
    BLOCKED,
    /** qits-projects refused the block; the reason is on the item's thread as a comment. */
    COMMENTED
  }

  /**
   * @param workId the work item, by its entity id or qualified id
   * @param reason what is in the way; not blank
   * @throws RuntimeException when qits-projects refused both or could not be reached
   */
  Outcome block(String workId, String reason);
}
