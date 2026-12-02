package eu.wohlben.qits.workspaces.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A RUNNING agent that waited for input gave its workspace up to another agent that wanted it. Only
 * the row changed: its harness keeps running and it stays in {@code workspaceId}, where {@link
 * AgentResumed} makes it RUNNING again. Everything else is {@link AgentPlaced}'s.
 */
public record AgentYielded(
    UUID eventId,
    String agentId,
    String workId,
    String workspaceId,
    String repositoryId,
    String repoName,
    String workQualifiedId,
    Instant occurredAt)
    implements QitsEvent {

  public AgentYielded {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public AgentYielded(
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      Instant occurredAt) {
    this(null, agentId, workId, workspaceId, repositoryId, null, null, occurredAt);
  }

  /** The shape before the readable twins (qits-2953): {@code repoName, workQualifiedId} left out. */
  public AgentYielded(
      UUID eventId,
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      Instant occurredAt) {
    this(eventId, agentId, workId, workspaceId, repositoryId, null, null, occurredAt);
  }
}
