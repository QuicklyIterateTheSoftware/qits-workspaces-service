package eu.wohlben.qits.workspaces.control;

/**
 * The qits-toggles toggles that move this service's git traffic to the Go githost, stage by stage
 * (epic qits-3133, feature qits-3142). Each answer is read at call time; false when the toggle is
 * off, unknown or cannot be read, which is exactly today's behaviour. Remove with qits-3168.
 */
public interface GitHostToggles {

  /** Workspace, agent and desk clones and fetches: a container's git base, set at its creation. */
  String AGENT_READS = "githost-go-agent-reads";

  /** Every REST and wire read of githost by a service: the mirror's clone, fetch and ls-remote. */
  String API_READS = "githost-go-api-reads";

  /** Every push and every repository-changing call: the mirror's pushes, agents' push base. */
  String WRITES = "githost-go-writes";

  /** Whether {@code slug} is on now. Never throws; false on any failure. */
  boolean on(String slug);
}
