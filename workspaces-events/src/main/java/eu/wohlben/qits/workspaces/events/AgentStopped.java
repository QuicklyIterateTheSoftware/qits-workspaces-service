package eu.wohlben.qits.workspaces.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A person or the desk stopped the agent (qits-1970, {@code POST /agents/{id}/stop}): its row is
 * STOPPED, which the scheduler never places, resumes, nudges or drives, and a placed agent's
 * harness was asked to stop on its daemon. Only a prompt to the agent or a restart starts it again;
 * a turn relayed by qits-projects waits on the row. Announced once per stop — stopping a STOPPED
 * agent says nothing.
 *
 * <p><b>{@code by}</b> is the stopping caller's principal, null (an absent key) when it is unknown.
 * <b>{@code byName}</b> is its readable twin (epic qits-2909, qits-2953): a person's username, looked
 * up in qits-idp by their UUID subject, or an agent's or service client's {@code tok-…} client id
 * unchanged; absent when it is unknown or qits-idp could not be asked. It is filled on the
 * publishing thread, as {@code repoName} and {@code workQualifiedId} are.
 * <b>{@code previous}</b> is the run state the agent had before, as its word: {@code RUNNING},
 * {@code YIELDED} or {@code QUEUED}. Everything else is {@link AgentPlaced}'s.
 */
public record AgentStopped(
    UUID eventId,
    String agentId,
    String workId,
    String workspaceId,
    String repositoryId,
    String by,
    String previous,
    String repoName,
    String workQualifiedId,
    String byName,
    Instant occurredAt)
    implements QitsEvent {

  public AgentStopped {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public AgentStopped(
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String by,
      String previous,
      Instant occurredAt) {
    this(
        null, agentId, workId, workspaceId, repositoryId, by, previous, null, null, null,
        occurredAt);
  }

  /** The shape before {@code byName} (qits-2953): {@code repoName, workQualifiedId} and no more. */
  public AgentStopped(
      UUID eventId,
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String by,
      String previous,
      String repoName,
      String workQualifiedId,
      Instant occurredAt) {
    this(
        eventId,
        agentId,
        workId,
        workspaceId,
        repositoryId,
        by,
        previous,
        repoName,
        workQualifiedId,
        null,
        occurredAt);
  }

  /** The shape before the readable twins (qits-2953): {@code repoName, workQualifiedId} left out. */
  public AgentStopped(
      UUID eventId,
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String by,
      String previous,
      Instant occurredAt) {
    this(
        eventId, agentId, workId, workspaceId, repositoryId, by, previous, null, null, null,
        occurredAt);
  }
}
