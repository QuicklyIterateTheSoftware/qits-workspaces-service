package eu.wohlben.qits.workspaces.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * An agent is REMOVED: the row stays as history, its credential and prompt draft are gone. The last
 * event about an agent, announced once — only by the write that flipped the row.
 *
 * <p><b>{@code reason} is one of eight words</b>, a plain {@code String} on the wire:
 *
 * <ul>
 *   <li>{@link #OBSOLETE_NEVER_PLACED} — obsolete and closed, and it never had a workspace.
 *   <li>{@link #OBSOLETE_WORKSPACE_GONE} — obsolete and closed, and its workspace is gone.
 *   <li>{@link #OBSOLETE_NEVER_STARTED} — obsolete and closed, and never started on its workspace,
 *       so no worktree of it was there, whatever the workspace's state (qits-2735).
 *   <li>{@link #FAILED_SLOT_UNCHECKED} — obsolete and closed, started on a workspace that stayed
 *       FAILED past {@code qits.workspace.agent.failed-slot-cleanup-after}: removed without its
 *       cleanup check, so its slot is released. {@code detail} names the slot, the agent, its item
 *       and its branch, for anything it never pushed to be recovered by hand (qits-2735).
 *   <li>{@link #UNKNOWN_TO_DAEMON} — its daemon no longer knows it: a removal whose answer never
 *       arrived, or a daemon that lost it.
 *   <li>{@link #RELEASED_IDLE_CLEAN} — released, closed, idle, and its worktrees clean and pushed.
 *   <li>{@link #DROPPED_IDLE_CLEAN} — its item was dropped, idle, and its worktrees clean and
 *       pushed (qits-1276).
 *   <li>{@link #DISCARDED} — a person or the project's delivery desk (which holds {@code qits:desk}
 *       on the discard door) discarded it.
 * </ul>
 *
 * <p><b>{@code harnessStopped}</b> is true exactly when the daemon answered this removal OK — its
 * harness and worktrees were removed by it. False says nothing was confirmed stopped: there was no
 * daemon to ask, the daemon no longer knew the agent, or a person's forced discard went past an
 * unreachable one. {@code detail} is the sentence the service logs. {@code discardedBy} names the
 * token subject of the caller who discarded the agent — set only for {@link #DISCARDED}, null for
 * every other reason and null when the caller is unknown; additive on the wire, for consumers that
 * care who pressed discard. Everything else is {@link AgentPlaced}'s.
 */
public record AgentRemoved(
    UUID eventId,
    String agentId,
    String workId,
    String workspaceId,
    String repositoryId,
    String reason,
    boolean harnessStopped,
    String detail,
    String discardedBy,
    String repoName,
    String workQualifiedId,
    Instant occurredAt)
    implements QitsEvent {

  /** Obsolete, closed, and never placed. */
  public static final String OBSOLETE_NEVER_PLACED = "OBSOLETE_NEVER_PLACED";

  /** Obsolete, closed, and its workspace is gone. */
  public static final String OBSOLETE_WORKSPACE_GONE = "OBSOLETE_WORKSPACE_GONE";

  /** Obsolete, closed, and never started on its workspace (qits-2735). */
  public static final String OBSOLETE_NEVER_STARTED = "OBSOLETE_NEVER_STARTED";

  /** Obsolete, closed, its workspace FAILED past the grace: removed unchecked (qits-2735). */
  public static final String FAILED_SLOT_UNCHECKED = "FAILED_SLOT_UNCHECKED";

  /** Its daemon no longer knows it. */
  public static final String UNKNOWN_TO_DAEMON = "UNKNOWN_TO_DAEMON";

  /** Released, idle and clean. */
  public static final String RELEASED_IDLE_CLEAN = "RELEASED_IDLE_CLEAN";

  /** Its work item dropped, idle and clean. */
  public static final String DROPPED_IDLE_CLEAN = "DROPPED_IDLE_CLEAN";

  /** Discarded by a person. */
  public static final String DISCARDED = "DISCARDED";

  public AgentRemoved {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public AgentRemoved(
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String reason,
      boolean harnessStopped,
      String detail,
      String discardedBy,
      Instant occurredAt) {
    this(
        null,
        agentId,
        workId,
        workspaceId,
        repositoryId,
        reason,
        harnessStopped,
        detail,
        discardedBy,
        null,
        null,
        occurredAt);
  }

  /** The shape before the readable twins (qits-2953): {@code repoName, workQualifiedId} left out. */
  public AgentRemoved(
      UUID eventId,
      String agentId,
      String workId,
      String workspaceId,
      String repositoryId,
      String reason,
      boolean harnessStopped,
      String detail,
      String discardedBy,
      Instant occurredAt) {
    this(
        eventId,
        agentId,
        workId,
        workspaceId,
        repositoryId,
        reason,
        harnessStopped,
        detail,
        discardedBy,
        null,
        null,
        occurredAt);
  }
}
