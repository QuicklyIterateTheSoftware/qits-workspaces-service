package eu.wohlben.qits.workspaces.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A workspace's runtime status turned RUNNING: its container runs and, on a runner, its daemon
 * dialled home. Announced once per transition — an inventory that finds a RUNNING row running again
 * says nothing — for a DIRECT row and a RUNNER row alike. {@code workspaceId} is the row id and
 * {@code repositoryId} the wrapper repository; the conventions are {@link AgentPlaced}'s.
 */
public record WorkspaceStarted(
    UUID eventId,
    String workspaceId,
    String repositoryId,
    Instant occurredAt,
    String repoName)
    implements QitsEvent {

  public WorkspaceStarted {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public WorkspaceStarted(
      String workspaceId,
      String repositoryId,
      Instant occurredAt) {
    this(null, workspaceId, repositoryId, occurredAt, null);
  }

  /** The shape before the readable twins (qits-2953): {@code repoName} left out. */
  public WorkspaceStarted(
      UUID eventId,
      String workspaceId,
      String repositoryId,
      Instant occurredAt) {
    this(eventId, workspaceId, repositoryId, occurredAt, null);
  }
}
