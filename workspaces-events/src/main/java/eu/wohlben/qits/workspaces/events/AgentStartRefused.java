package eu.wohlben.qits.workspaces.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * An agent was not started, and {@code detail} says why: the daemon's refusal, verbatim, or the
 * sentence this service stores when the agent's workspace never came up. Announced once per
 * distinct detail, not every scheduler pass; an accepted start ({@link AgentStarted}) ends the
 * refusal. Everything else is {@link AgentPlaced}'s.
 */
public record AgentStartRefused(
    UUID eventId,
    String agentId,
    String workId,
    String workspaceId,
    String repositoryId,
    String detail,
    Instant occurredAt,
    String repoName,
    String workQualifiedId)
    implements QitsEvent {

  public AgentStartRefused {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public AgentStartRefused(
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String detail,
      Instant occurredAt) {
    this(null, agentId, workId, workspaceId, repositoryId, detail, occurredAt, null, null);
  }

  /** The shape before the readable twins (qits-2953): {@code repoName, workQualifiedId} left out. */
  public AgentStartRefused(
      UUID eventId,
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String detail,
      Instant occurredAt) {
    this(eventId, agentId, workId, workspaceId, repositoryId, detail, occurredAt, null, null);
  }
}
