package eu.wohlben.qits.workspaces.control;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.workspaces.dto.AgentDto;
import eu.wohlben.qits.workspaces.dto.WaitView;
import eu.wohlben.qits.workspaces.dto.WorkItemWorkspaceDto;
import eu.wohlben.qits.workspaces.entity.AgentBranch;
import eu.wohlben.qits.workspaces.entity.AgentHarness;
import eu.wohlben.qits.workspaces.entity.AgentRunState;
import eu.wohlben.qits.workspaces.entity.AgentState;
import eu.wohlben.qits.workspaces.entity.AgentWait;
import eu.wohlben.qits.workspaces.entity.AgentWorktree;
import eu.wohlben.qits.workspaces.entity.Workspace;
import eu.wohlben.qits.workspaces.entity.WorkspacePlacement;
import eu.wohlben.qits.workspaces.entity.WorkspaceRuntimeStatus;
import eu.wohlben.qits.workspaces.entity.WorkspaceStatus;
import eu.wohlben.qits.workspaces.error.BadRequestException;
import eu.wohlben.qits.workspaces.error.ConflictException;
import eu.wohlben.qits.workspaces.error.DomainException;
import eu.wohlben.qits.workspaces.error.ForbiddenException;
import eu.wohlben.qits.workspaces.error.NotFoundException;
import eu.wohlben.qits.workspaces.events.AgentCleanupDeferred;
import eu.wohlben.qits.workspaces.events.AgentActivityChanged;
import eu.wohlben.qits.workspaces.events.AgentHarnessExited;
import eu.wohlben.qits.workspaces.events.AgentNudged;
import eu.wohlben.qits.workspaces.events.AgentObsolete;
import eu.wohlben.qits.workspaces.events.AgentPlaced;
import eu.wohlben.qits.workspaces.events.AgentRemoved;
import eu.wohlben.qits.workspaces.events.AgentRequeued;
import eu.wohlben.qits.workspaces.events.AgentResumed;
import eu.wohlben.qits.workspaces.events.AgentStartRefused;
import eu.wohlben.qits.workspaces.events.AgentStarted;
import eu.wohlben.qits.workspaces.events.AgentStopped;
import eu.wohlben.qits.workspaces.events.AgentYielded;
import eu.wohlben.qits.workspaces.events.WorkspaceRemoved;
import eu.wohlben.qits.workspaces.events.WorkspaceStopped;
import eu.wohlben.qits.workspaces.persistence.AgentBranchRepository;
import eu.wohlben.qits.workspaces.persistence.AgentWaitRepository;
import eu.wohlben.qits.workspaces.persistence.AgentWorktreeRepository;
import eu.wohlben.qits.workspaces.persistence.WorkspacePromptAttachmentRepository;
import eu.wohlben.qits.workspaces.persistence.WorkspacePromptDraftRepository;
import eu.wohlben.qits.workspaces.persistence.WorkspaceRepository;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>Agents, and the workspaces they run in</b> (qits-1152, decisions D2–D7, D10, D14–D18, D22,
 * D24 of the superproject's {@code agent-workspace-decoupling-plan.md}).
 *
 * <p>A workspace is a <em>slot</em>: one container on an execution target, scoped to a project's wrapper. An
 * agent is one work item's coding agent and its worktree inside a workspace. A workspace hosts many
 * agents. An agent waiting for input yields its slot when another agent wants it: its harness keeps
 * running, and the workspace takes one more agent. It is RUNNING again once it has something to
 * hear or works again (qits-1212).
 *
 * <h2>The doors write rows; one scheduler acts on the daemons</h2>
 *
 * <p>Every door here — dispatch, delivery, entity, a person's create, a release's resolution —
 * writes the agent row and answers at once. The daemon calls (start, turn, cleanup check,
 * remove) are made by {@link #reconcile}, one pass at a time on one thread, kicked after every door
 * and run on a timer by {@code wiring/AgentSweep}. So two calls about one agent never race, and
 * what is still to be done is always a row: a restart loses nothing.
 *
 * <p>A pass, in order:
 *
 * <ol>
 *   <li><b>Resume</b>: every YIELDED agent that has something to hear is RUNNING again at once,
 *       even beside another RUNNING agent — a resume goes before a new agent (D17).
 *   <li><b>Place</b>: each QUEUED agent goes to an empty workspace of its wrapper and posture, else
 *       to a new workspace while no lease of this service waits for a slot (an admin agent: a new DIRECT admin
 *       workspace), else to a workspace whose agents have all yielded, else it stays QUEUED.
 *   <li><b>Repair stale idle</b> (qits-1511): a placed ACTIVE agent its daemon reads IDLE or
 *       WAITING, with no {@code waitingSince}, nothing pending, and no frame for {@code
 *       qits.workspace.agent.stale-idle-after} — longer than the daemon's background-work grace — is
 *       treated as waiting since its last frame, so the yield and the nudge see it. A daemon that
 *       swallowed the Stop of a turn would otherwise leave it idle for good ({@link
 *       #repairStaleIdle}).
 *   <li><b>Yield</b>: a RUNNING agent that has waited for input longer than {@code
 *       qits.workspace.agent.yield-after} — counted from its last frame or typed turn too, so a
 *       turn not yet taken is not yielded from under it — gives up its slot when another agent
 *       wants it. Only the row changes: no daemon call, and its harness keeps running.
 *   <li><b>Nudge</b> (qits-1460): a dispatched agent that ended its turn with no open wait and no
 *       explicit block on its item, and has been quiet for {@code qits.workspace.agent.nudge-after},
 *       is handed {@link #nudgeText} as its next turn — or {@link #selfBlockedNudgeText}, when the
 *       only block is an explicit one it set itself (qits-1511) — at most {@code
 *       qits.workspace.agent.nudge-limit} times in a row, each waiting twice as long as the one
 *       before ({@link #nudgeIdle}).
 *   <li><b>Drive</b>: a RUNNING agent whose daemon answers is started (again after a daemon restart:
 *       its credential lives only in daemon memory) and is told what it has still to hear. A placed
 *       YIELDED agent is started too when this process has not started it on its daemon's current
 *       connection — after a reconnect or a restart of this service — but only started: it stays
 *       YIELDED and hears nothing until it is RUNNING again (qits-1212). A RUNNING agent whose
 *       workspace is FAILED — it never came up — is queued for another workspace, the reason
 *       stored as its start refusal, unless it started there: then its worktree is in that volume
 *       and, with no daemon, it waits for the workspace (qits-1233). A live daemon on the FAILED
 *       slot does not keep a never-started agent there (qits-1750).
 *   <li><b>Obsolete the dropped</b> (qits-1276): an ACTIVE agent whose work item is DROPPED is
 *       made OBSOLETE, released or not. A dropped item's branch is never released, so without this
 *       its agent would hold its worktree and slot for good.
 *   <li><b>Obsolete the released and closed</b> (qits-1605): an ACTIVE agent of a VERIFIED or
 *       DONE item is made OBSOLETE once its wrapper branch's work has been released — by a release
 *       that consumed the branch, or by the branch being gone from the git host or merged into the
 *       default branch ({@link #obsoleteReleasedClosed}). A release alone never ends an agent: the
 *       wrapper can release before the item's other repositories do and before it is verified,
 *       and the agent still works. Release and close end it in whichever order they come; a
 *       release of a closed item's branch ends it at once ({@link #resolveReleasedBranch}).
 *   <li><b>Clean up</b> (D4, D5, D7): an OBSOLETE agent whose work item is closed (VERIFIED,
 *       DONE or DROPPED) and that has been idle for {@code qits.workspace.agent.cleanup-idle} is
 *       removed if its worktrees are clean and pushed; otherwise it is handed the cleanup prompt
 *       instead. Whatever its slot's state (qits-2735): one never placed, whose slot is gone, or
 *       that never started on its slot is removed first, before any pending turn or activity is
 *       weighed; a STOPPED agent's pending turn holds nothing, and one with leftover work is left
 *       for a person rather than prompted; a FAILED slot that may hold its worktree is started
 *       under the per-slot backoff, and past {@code
 *       qits.workspace.agent.failed-slot-cleanup-after} the agent is removed unchecked so the slot
 *       is released.
 *   <li><b>Remove empty workspaces</b> (D2).
 * </ol>
 */
@ApplicationScoped
public class AgentService {

  private static final Logger LOG = Logger.getLogger(AgentService.class);

  /** The D7 prompt, ahead of the list of what the check found. */
  static final String CLEANUP_PROMPT =
      "Your work item is released, so this worktree is about to be removed, but the cleanup check"
          + " found work in it that never reached the git host. Either release these changes if"
          + " they were meant to be part of your work, or discard them. Only in special and rare"
          + " cases, if they are blocked somehow, create a new ticket and push them under that"
          + " workId. Say explicitly what you committed, why, and why it has not been released yet.";

  /** {@link #CLEANUP_PROMPT} for an agent whose work item was dropped (qits-1276). */
  static final String DROPPED_CLEANUP_PROMPT =
      "Your work item was dropped, so this worktree is about to be removed, but the cleanup check"
          + " found work in it that never reached the git host. Release nothing for the dropped"
          + " item. If the work is still wanted, create a new ticket and push it under that"
          + " workId; otherwise discard it. Say explicitly which you did, and why.";

  /** A dropped item's status word: its agent is made OBSOLETE without a release (qits-1276). */
  private static final String DROPPED = "DROPPED";

  /** Why the sweep leaves an agent whose harness works in the background (qits-1233). */
  private static final String BUSY_IN_BACKGROUND = "busy: its harness has background work running";

  /** The statuses that end an item (D4): the cleanup sweep removes a closed item's OBSOLETE agents. */
  private static final Set<String> CLOSING_STATUSES = Set.of("VERIFIED", "DONE", "DROPPED");

  /**
   * The closing statuses that still need a release of the agent's branch before it is OBSOLETE
   * (qits-1605): DROPPED needs none ({@link #obsoleteDropped}).
   */
  private static final Set<String> RELEASED_CLOSING_STATUSES = Set.of("VERIFIED", "DONE");

  /**
   * The statuses between two phases (qits-1460): the agent's phase is finished, and its next turn
   * comes from the platform's own dispatch — a person approves REFINED to READY_FOR_DEV, the
   * platform starts implement and verify. An idle agent there is not stalled and is never nudged:
   * "carry on with the phase" would push it into work nobody started.
   */
  private static final Set<String> BETWEEN_PHASES = Set.of("REFINED", "READY_FOR_DEV", "IMPLEMENTED");

  /** A branch name git and the daemon both take: no leading dash, no spaces or control characters. */
  private static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}");

  /** Who the audit line names for a dispatch: the door carries no caller principal (qits-1973). */
  private static final String DISPATCH_DOOR = "the dispatch door";

  /** What a dispatch did about the agent. */
  public enum AgentLaunch {
    /** The agent has a slot; it starts (or hears the instruction) once its daemon answers. */
    SCHEDULED,
    /** The agent was already running; nothing was started and the instruction was not sent. */
    SKIPPED_RUNNING,
    /** No slot is free; the agent waits for one. */
    QUEUED
  }

  /** What a request to create an agent says (the dispatch door and a person's door). */
  public record AgentRequest(
      String repositoryId,
      String wrapperBranch,
      String workId,
      String entityId,
      String ticketId,
      String epicId,
      boolean admin,
      AgentHarness harness,
      String instruction,
      EntityFacts facts) {}

  /**
   * The dispatch door's answer.
   *
   * @param agent the agent, fresh or found
   * @param fresh whether this call created it; false on a re-press, which is not an error
   * @param agentIdentity the principal the agent's own calls carry: its token's subject; null
   *     while it holds none
   */
  public record Dispatch(AgentDto agent, boolean fresh, AgentLaunch agentLaunch, String agentIdentity) {}

  /**
   * The delivery door's answer. The flags say which arm the call took, read from the agent's state;
   * the turn itself is said by the scheduler. All three false with a null {@code agentId}: nobody
   * works on the item.
   */
  public record Delivery(
      String agentId, boolean delivered, boolean launched, boolean resumed, String detail) {}

  /**
   * The interrupt door's answer (epic qits-1667): the ESC reached the agent's harness. A refusal is
   * an exception, never {@code interrupted: false}.
   */
  public record Interrupt(String agentId, boolean interrupted, String detail) {}

  /** The entity and blocked doors' answer: the agent the facts are stored on, and whether it heard them live. */
  public record EntityMark(String agentId, boolean applied) {}

  /**
   * The released-branch door's answer: whether an ACTIVE agent (or an old-model workspace) owned the
   * branch, and the agents marked OBSOLETE by it — only those whose item was already closed
   * (qits-1605).
   */
  public record Resolution(boolean resolved, List<String> agentIds) {}

  @Inject AgentWorktreeRepository agents;

  @Inject AgentBranchRepository agentBranches;

  @Inject WorkspaceRepository workspaceRepository;

  @Inject WorkspaceService workspaces;

  @Inject RepositoryLookup repositories;

  @Inject WorkspacePromptDraftRepository drafts;

  @Inject WorkspacePromptAttachmentRepository attachments;

  @Inject WorkspaceAddressPlanes addressPlanes;

  @Inject GitIdentity gitIdentity;

  @Inject WorkspaceChangePublisher changePublisher;

  /** The daemons' agent surface. Absent: no agent is ever started. */
  @Inject Instance<AgentDaemon> daemon;

  /** The cleanup check one agent's discard asks, shared with the workspace verbs (qits-1263). */
  @Inject AgentWorktreeGuard worktrees;

  /** The agent credential's issuer. Absent: agents carry no credential of their own. */
  @Inject Instance<CredentialCommissioner> commissioner;

  @Inject Instance<AgentActivityView> activity;

  @Inject Instance<WorkspaceDaemonLiveness> liveness;

  /**
   * Declared waits (qits-1153): swept every pass, and their subjects looked up again (epic
   * qits-1681; every few minutes while OPEN since qits-1961); they also own the waiting relay to
   * qits-projects.
   */
  @Inject AgentWaits waits;

  @Inject AgentWaitRepository waitRows;

  /** What an agent needs a person for (epic qits-1681): evaluated after a flip, a mark and each pass. */
  @Inject AgentAttentions attentions;

  /**
   * The lifecycle events (qits-1236), each announced after the write it reports committed. Absent:
   * nothing is announced.
   */
  @Inject Instance<LifecycleAnnouncer> lifecycle;

  /**
   * How long a RUNNING agent waits for input before it yields its slot to another agent that wants
   * it — the blocked-detection time ({@code qits.projects.agent-waiting.debounce}, 30 s).
   */
  @ConfigProperty(name = "qits.workspace.agent.yield-after", defaultValue = "PT30S")
  Duration yieldAfter;

  /**
   * How long a live TARGET slot whose agents are all STOPPED keeps its lease before {@link
   * #releaseStoppedSlots} gives it back (qits-3174); negative: never.
   */
  @ConfigProperty(name = "qits.workspace.agent.stopped-slot-release-after", defaultValue = "PT2M")
  Duration stoppedSlotReleaseAfter;

  /**
   * How long a dispatched agent may sit quiet after ending its turn with nothing open before it is
   * nudged (qits-1460, {@link #nudgeIdle}); zero or negative: never.
   */
  @ConfigProperty(name = "qits.workspace.agent.nudge-after", defaultValue = "PT20M")
  Duration nudgeAfter;

  /**
   * At most this many nudges in a row, with no other turn between them (qits-1460), each waiting
   * twice as long as the one before (qits-1511).
   */
  @ConfigProperty(name = "qits.workspace.agent.nudge-limit", defaultValue = "3")
  int nudgeLimit;

  /**
   * How long an agent its daemon reads IDLE or WAITING may go with no frame and no {@code
   * waitingSince} before it is treated as waiting since its last frame (qits-1511, {@link
   * #repairStaleIdle}); zero or negative: never. Just past the daemon's background-work grace.
   */
  @ConfigProperty(name = "qits.workspace.agent.stale-idle-after", defaultValue = "PT65M")
  Duration staleIdleAfter;

  /**
   * How long after a RUNNING agent's harness died unasked and was put back on its session ({@link
   * #onHarnessExited}, qits-2809) a second unasked death of the same session is left as it is
   * rather than put back again: a session that kills its harness on every resume must not loop.
   */
  @ConfigProperty(name = "qits.workspace.agent.unasked-exit-requeue-window", defaultValue = "PT10M")
  Duration unaskedExitRequeueWindow;

  /** The session an unasked harness exit put back, and when (qits-2809). */
  private record UnaskedExit(String sessionId, Instant at) {}

  /**
   * The last unasked harness exit put back per agent (qits-2809), for {@link
   * #unaskedExitRequeueWindow}. In memory, per service instance: a restart forgets it, and the
   * worst that costs is one more resume.
   */
  private final Map<UUID, UnaskedExit> unaskedExits = new ConcurrentHashMap<>();

  /** A push the daemon reported, kept until its repository name maps to an id. */
  private record PendingPush(UUID agentId, String repositoryName, String branch, String sha, Instant pushedAt) {}

  /** Pushes whose repository qits-projects could not name yet; tried again every pass. */
  private final Queue<PendingPush> unresolvedPushes = new ConcurrentLinkedQueue<>();

  /** How long a push whose repository cannot be named is tried again before it is given up. */
  static final Duration PUSH_RETRY_LIMIT = Duration.ofHours(1);

  /**
   * The cause relayed to qits-projects when a waiting agent is removed and no other live agent of
   * its item waits (qits-1274): a REMOVED agent's frames are ignored, so its wait would stand.
   */
  static final String CAUSE_REMOVED = "AgentRemoved";

  /**
   * The cause relayed to qits-projects when a fresh agent is dispatched on an item (qits-1274): it
   * has not waited yet, and must not inherit the previous agent's wait.
   */
  static final String CAUSE_DISPATCHED = "AgentDispatched";

  /**
   * The cause relayed to qits-projects when an idle agent with no turn-ended report is treated as
   * waiting ({@link #repairStaleIdle}, qits-1511).
   */
  static final String CAUSE_STALE_IDLE = "StaleIdle";

  /**
   * The cause relayed to qits-projects when a RUNNING agent's harness died unasked while it waited
   * (qits-2809, {@link #onHarnessExited}): it is resumed on its session, so the wait its last
   * frame reported is over.
   */
  static final String CAUSE_HARNESS_DIED = "HarnessDied";

  /**
   * How often the pass asks git whether a closed item's unreleased agent's wrapper branch holds
   * anything the default branch lacks (qits-1605, {@link #obsoleteReleasedClosed}); zero or
   * negative: every pass.
   */
  @ConfigProperty(name = "qits.workspace.agent.closed-branch-check-every", defaultValue = "PT5M")
  Duration closedBranchCheckEvery;

  /** When {@link #obsoleteReleasedClosed} last asked git about an agent (qits-1605). */
  private final Map<UUID, Instant> closedBranchCheckedAt = new ConcurrentHashMap<>();

  /** How long an OBSOLETE agent must be idle before the cleanup sweep looks at it (D4). */
  @ConfigProperty(name = "qits.workspace.agent.cleanup-idle", defaultValue = "PT30S")
  Duration cleanupIdle;

  /**
   * How long an OBSOLETE agent started on a FAILED slot waits for the slot to come back for its
   * cleanup check (qits-2735), counted from when it went OBSOLETE; after that it is removed
   * unchecked and the slot released. The row stores no time of failure, only its error.
   */
  @ConfigProperty(name = "qits.workspace.agent.failed-slot-cleanup-after", defaultValue = "PT24H")
  Duration failedSlotCleanupAfter;

  /** How long a delivered turn waits for a busy agent's turn to end before it is said anyway. */
  @ConfigProperty(name = "qits.workspace.agent-dispatch.launch-window-ms", defaultValue = "900000")
  long turnWindowMs;

  /** Whether a delivery's {@code compactFirst} is honoured; off until somebody reads a transcript. */
  @ConfigProperty(name = "qits.workspace.agent-dispatch.compact-before-turn", defaultValue = "false")
  boolean compactBeforeTurn;

  /**
   * The {@code qits-agent-config} repository a start's {@link AgentDaemon.AgentConfig} names
   * (qits-1382), so the daemon checks out the agent's own branch of it before launching the
   * harness. Blank reads as absent (MicroProfile config's own rule for an empty value), which is
   * why these are {@code Optional<String>} rather than {@code String}: a deployment that renders
   * {@code KEY=} must turn the feature off, not hand the daemon an empty id.
   */
  @ConfigProperty(name = "qits.workspace.agent-config.repository-id")
  Optional<String> agentConfigRepositoryId;

  /** The other half of the pair above; see it for why both are {@code Optional<String>}. */
  @ConfigProperty(name = "qits.workspace.agent-config.repository-path")
  Optional<String> agentConfigRepositoryPath;

  /** A workspace with no agent ever assigned is removed after this long (a crash between create and assign). */
  private static final Duration ORPHAN_SLOT_GRACE = Duration.ofMinutes(2);

  /**
   * The agents started on the current connection of their workspace's daemon, by agent id, with
   * the workspace row. Cleared for a workspace whenever its daemon connects or goes: the daemon
   * keeps the agent credential in memory only, so after a restart every placed agent is started
   * again, a YIELDED one included (qits-1212). Empty in a fresh process for the same reason: a
   * start of an agent whose harness still runs launches nothing in the daemon, and ignores its
   * instruction, so the pending turn stays on the row for {@link #drive} to say (qits-1225).
   */
  private final Map<UUID, Long> started = new ConcurrentHashMap<>();

  /** Since when a pending turn waits for a busy agent, for {@link #turnWindowMs}. */
  private final Map<UUID, Instant> pendingSince = new ConcurrentHashMap<>();

  /** The last refusal logged per agent, so a refusing daemon is logged once and not every pass. */
  private final Map<UUID, String> lastRefusal = new ConcurrentHashMap<>();

  /**
   * The last reason the cleanup sweep logged for leaving an agent alone, so each is logged once and
   * not every pass (qits-1233). An agent leaves it when it is REMOVED.
   */
  private final Map<UUID, String> lastSkip = new ConcurrentHashMap<>();

  /**
   * The last failure logged per empty slot {@link #removeEmptyWorkspaces} could not discard, so it
   * is logged at WARN once per slot and message (qits-2735). A slot leaves it once removed.
   */
  private final Map<Long, String> lastSlotRemovalFailure = new ConcurrentHashMap<>();

  /** The first wait before an agent whose workspace failed again is placed again (qits-1233). */
  static final Duration REQUEUE_BACKOFF = Duration.ofMinutes(1);

  /** The longest wait before such an agent is placed again: it doubles up to this. */
  static final Duration REQUEUE_BACKOFF_MAX = Duration.ofMinutes(30);

  /** An agent taken out of a workspace that never came up: how often in a row, and when it may be placed. */
  private record Requeued(int times, Instant notBefore) {}

  /**
   * The agents taken out of a FAILED workspace (qits-1233), by id. The first time the agent is
   * placed again at once; every further time in a row waits {@link #REQUEUE_BACKOFF}, doubled up to
   * {@link #REQUEUE_BACKOFF_MAX}, so a target that keeps failing is not handed a new workspace every
   * pass. An accepted start ends the row. In memory: a restart places it again at once.
   */
  private final Map<UUID, Requeued> requeued = new ConcurrentHashMap<>();

  /**
   * How many provision failures in a row, with the same cause, an agent is requeued through before
   * it is STOPPED and its item blocked instead (qits-3007). Zero or negative: requeued forever, as
   * before.
   */
  @ConfigProperty(name = "qits.workspace.agent.provision-failure-limit", defaultValue = "3")
  int provisionFailureLimit;

  /**
   * How many provision failures of one cause for one repository, within {@link
   * #provisionFailureAlarmWindow}, log one ERROR — which qits-observability folds into an error
   * issue (qits-3007, qits-2538). Zero or negative: never.
   */
  @ConfigProperty(name = "qits.workspace.provision-failure-alarm.count", defaultValue = "5")
  int provisionFailureAlarmCount;

  /** The window {@link #provisionFailureAlarmCount} is counted in, and re-armed after. */
  @ConfigProperty(name = "qits.workspace.provision-failure-alarm.window", defaultValue = "PT1H")
  Duration provisionFailureAlarmWindow;

  /** What blocks the item of an agent stopped for its provision failures. Absent: nothing is. */
  @Inject Instance<WorkItemBlocker> workBlocker;

  /** The principal an agent stopped for its provision failures is stopped by (qits-3007). */
  static final String PROVISION_FAILURES_BY = "qits-workspaces";

  /**
   * The provision failures per repository and cause within {@link #provisionFailureAlarmWindow}
   * (qits-3007), and when each key last raised its ERROR. In memory: the signal is about the last
   * hour, which a restart loses little of.
   */
  private final Map<String, java.util.Deque<Instant>> provisionFailuresByCause =
      new ConcurrentHashMap<>();

  private final Map<String, Instant> provisionAlarmedAt = new ConcurrentHashMap<>();

  /**
   * The STOPPED or FAILED slots a pass asked to start for an agent with a turn to hear (qits-2265),
   * by workspace row id, under {@link #requeued}'s backoff: the first ask is made at once, and one
   * that left the row STOPPED (refused, or qits-system could not be asked) or that failed again (no
   * daemon dialed home) is not made again before {@link #REQUEUE_BACKOFF}, doubled up to {@link
   * #REQUEUE_BACKOFF_MAX}, so a slot that cannot start is not asked every pass. A failure does not
   * end the row — the wait grows across failed retries; its daemon connecting, or a start accepted
   * there, does. In memory: a restart asks again at once.
   */
  private final Map<Long, Requeued> slotStarts = new ConcurrentHashMap<>();

  /**
   * How many failures in a row a TARGET slot is started over again in place for (qits-3002) while
   * {@link #provisionFailureLimit} is off. With the limit on, the agent's stop at the limit ends it.
   */
  static final int REUSE_FAILURES_MAX = 3;

  /**
   * How often a failed slot's in-place restart is asked while it still reads FAILED before it is
   * given up for a fresh slot (qits-3002): a slot whose start cannot even be asked is not waited on
   * forever.
   */
  static final int REUSE_ASKS_MAX = 3;

  /**
   * Since when each live TARGET slot has had only STOPPED agents (qits-3174, {@link
   * #releaseStoppedSlots}), by workspace row id. In memory: a restart starts every grace again.
   */
  private final Map<Long, Instant> stoppedSlotSince = new ConcurrentHashMap<>();

  /**
   * The queued agents whose wait for a workspace slot was logged, so it is logged once and not every
   * pass (qits-1228). An agent leaves it when it is placed or no longer queued, so a re-queue logs
   * again and the set never outgrows the queue.
   */
  private final Set<UUID> waitingForCapacity = ConcurrentHashMap.newKeySet();

  private final ExecutorService pass =
      Executors.newSingleThreadExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "agent-scheduler");
            thread.setDaemon(true);
            return thread;
          });

  /**
   * The slot starts a pass asks for an agent's turn ({@link #startSlotForTurn}, qits-2265), one at
   * a time and off the pass: a FAILED row's start retires the lease it still names and may wait
   * {@link TargetPlacement#ENDING_DEADLINE} for it to end, which the pass must not do holding
   * {@code passLock}.
   */
  private final ExecutorService slotStarter =
      Executors.newSingleThreadExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "agent-slot-starter");
            thread.setDaemon(true);
            return thread;
          });

  private final AtomicBoolean kicked = new AtomicBoolean();

  /**
   * Two locks, so a door never waits on a daemon. {@code passLock} serialises the scheduler's
   * passes, whose daemon calls can take a request timeout each; {@code placeLock} guards only
   * placement (resume and place), which the dispatch door also runs, and which makes no daemon call.
   */
  private final Object passLock = new Object();

  private final Object placeLock = new Object();

  @PreDestroy
  void shutdown() {
    pass.shutdownNow();
    slotStarter.shutdownNow();
  }

  // --- the doors ----------------------------------------------------------------------------------

  /**
   * <b>There should be an agent working on this work item</b> — the dispatch door, said
   * idempotently. An ACTIVE agent of the item is the answer ({@code fresh:false}); so is its newest
   * OBSOLETE agent on the same wrapper branch, made ACTIVE again and told the instruction
   * (qits-1217); otherwise one is created and placed. Found or revived on the same wrapper branch,
   * the agent forgets that a release consumed its branch (qits-1605): it may make new work that
   * release does not hold, so closing the item alone no longer ends it — the next release does.
   * Never a 409 for an existing agent: the caller presses this to reach a state. A STOPPED agent
   * found here is started again with the instruction (qits-1973): a dispatch is a deliberate press,
   * as a person's prompt or a restart is, unlike the machine delivery door, which leaves it STOPPED
   * (qits-1970). A freshly created agent is relayed to qits-projects as not
   * waiting ({@link #CAUSE_DISPATCHED}, qits-1274), so the item does not keep a former agent's wait.
   *
   * @throws NotFoundException no such repository; nothing is created
   * @throws BadRequestException no work item, or a wrapper branch git will not take
   */
  public Dispatch dispatch(AgentRequest request) {
    String workId = trimmed(request.workId());
    if (workId == null) {
      throw new BadRequestException("A work item is required: every agent works on one (D24).");
    }
    String wrapperBranch = trimmed(request.wrapperBranch());
    if (wrapperBranch == null || !BRANCH.matcher(wrapperBranch).matches()) {
      throw new BadRequestException("Invalid wrapper branch: " + request.wrapperBranch());
    }
    RepositoryLookup.RepositoryView repository = repositories.require(request.repositoryId());
    String defaultBranch = defaultBranchOf(repository);
    if (wrapperBranch.equals(defaultBranch)) {
      throw new BadRequestException(
          "'" + wrapperBranch + "' is the repository's default branch; an agent never works on it.");
    }

    Optional<Found> existing = activeOrRevived(workId, wrapperBranch);
    if (existing.isPresent()) {
      return found(existing.get(), request);
    }

    UUID id = Ids.newId();
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                AgentWorktree agent = new AgentWorktree();
                agent.id = id;
                agent.repositoryId = repository.id();
                agent.workId = workId;
                agent.entityId = trimmed(request.entityId());
                agent.ticketId = trimmed(request.ticketId());
                agent.epicId = trimmed(request.epicId());
                agent.wrapperBranch = wrapperBranch;
                agent.harness = request.harness() == null ? AgentHarness.CLAUDE : request.harness();
                agent.admin = request.admin();
                agent.pendingText = trimmed(request.instruction());
                agent.gitRefs = GitRefs.write(gitRefsFor(wrapperBranch, defaultBranch));
                agent.createdAt = Instant.now();
                agent.queuedAt = agent.createdAt;
                applyFacts(agent, request.facts(), null, null);
                agents.persist(agent);
                agents.flush();
              });
    } catch (RuntimeException raced) {
      // Two dispatches for one item: the loser answers the winner, as a re-press would.
      Optional<Found> winner = activeOrRevived(workId, wrapperBranch);
      if (winner.isEmpty()) {
        throw raced;
      }
      return found(winner.get(), request);
    }
    LOG.infof("Agent %s created for work item %s on %s", id, workId, wrapperBranch);
    waits.relayActivity(workId, id, false, CAUSE_DISPATCHED, null, Instant.now());
    mintToken(id);
    placeQueued();
    kick();
    AgentWorktree placed = require(id);
    return new Dispatch(
        view(placed),
        true,
        placed.runState == AgentRunState.QUEUED ? AgentLaunch.QUEUED : AgentLaunch.SCHEDULED,
        placed.commissionedTokenSubject);
  }

  /** The item's agent a dispatch answers with, and whether this dispatch revived it. */
  private record Found(UUID id, boolean revived) {}

  /**
   * The item's ACTIVE agent; else its newest OBSOLETE one when that stands on the same wrapper
   * branch, made ACTIVE again (qits-1217). An agent is OBSOLETE once its item is closed — after a
   * release of its wrapper branch for VERIFIED or DONE (qits-1605), without one for DROPPED
   * (qits-1276) — and an item can be reopened and dispatched again; the agent keeps its worktree,
   * session and slot until the sweep removes it: a second agent on the same wrapper branch would be
   * refused by its daemon ("already checked out") for as long as the first stands. A revive clears
   * the obsolete and cleanup marks and the release's consumed marker (qits-1605): the revived agent
   * waits for a release of its new work. An OBSOLETE agent on another wrapper branch is left alone,
   * and the caller creates a new agent.
   *
   * <p>Two dispatches that revive at once are settled by {@code uq_agent_worktree_active_work}: the
   * loser answers the winner.
   */
  private Optional<Found> activeOrRevived(String workId, String wrapperBranch) {
    Optional<AgentWorktree> active =
        QuarkusTransaction.requiringNew().call(() -> agents.findActiveByWorkId(workId));
    if (active.isPresent()) {
      return Optional.of(new Found(active.get().id, false));
    }
    Optional<UUID> revived;
    try {
      revived =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    AgentWorktree live = agents.findLiveByWorkId(workId).orElse(null);
                    if (live == null
                        || live.state != AgentState.OBSOLETE
                        || !wrapperBranch.equals(live.wrapperBranch)) {
                      return Optional.<UUID>empty();
                    }
                    live.state = AgentState.ACTIVE;
                    live.obsoleteAt = null;
                    live.cleanupPromptedAt = null;
                    clearConsumed(live);
                    // Cleared in the same transaction as the revive (qits-1562): a pass between
                    // the two would read the stale DROPPED and obsolete it straight back.
                    if (isDropped(live.entityStatus)) {
                      live.entityStatus = null;
                    }
                    agents.flush();
                    return Optional.of(live.id);
                  });
    } catch (RuntimeException raced) {
      Optional<AgentWorktree> winner =
          QuarkusTransaction.requiringNew().call(() -> agents.findActiveByWorkId(workId));
      if (winner.isEmpty()) {
        throw raced;
      }
      return Optional.of(new Found(winner.get().id, false));
    }
    revived.ifPresent(
        id ->
            LOG.infof(
                "Agent %s of work item %s is ACTIVE again: dispatched again on %s after its item"
                    + " closed and made it obsolete",
                id, workId, wrapperBranch));
    return revived.map(id -> new Found(id, true));
  }

  /** The agent is no longer placed in its slot, nor started there (qits-2007). */
  private static void unplaced(AgentWorktree agent) {
    agent.placedAt = null;
    agent.startedAt = null;
  }

  /** A run state just written: when it is QUEUED, the agent is queued from now (qits-2007). */
  private static void queuedIfSo(AgentWorktree agent) {
    if (agent.runState == AgentRunState.QUEUED) {
      agent.queuedAt = Instant.now();
    }
  }

  /**
   * A resume to RUNNING (qits-2007): a yielded agent kept its placement and its harness, so its
   * times stay; one stopped before has none, and is placed from {@code when}.
   */
  private static void placedIfNot(AgentWorktree agent, Instant when) {
    if (agent.placedAt == null) {
      agent.placedAt = when;
    }
  }

  /** Forgets that a release consumed the agent's wrapper branch (qits-1605). */
  private static void clearConsumed(AgentWorktree agent) {
    agent.branchConsumedAt = null;
    agent.consumedVersion = null;
    agent.consumedCommit = null;
  }

  /**
   * A dispatch that found the item's agent: its facts refreshed, an idle one told the instruction.
   * A revived agent is told it whatever its run state, a running one included, as a delivery is:
   * it is a new instruction for an agent that has worked on the item before, not a re-press.
   *
   * <p>A STOPPED agent, revived or not, is started again (qits-1973): a dispatch is a deliberate
   * press by a person or the delivery desk, so it acts as a person's prompt or a restart does, not
   * as the machine delivery door (qits-1970). The instruction is appended after any turn that waited
   * on the row — never dropped because one did — and the agent goes back to the scheduler as a
   * YIELDED one (QUEUED, when it was stopped before it had a workspace), whose resume makes it
   * RUNNING with {@code AgentResumed(TURN_PENDING)}; a QUEUED one is offered a slot at once, as a
   * fresh agent is.
   */
  private Dispatch found(Found found, AgentRequest request) {
    UUID id = found.id();
    String instruction = trimmed(request.instruction());
    boolean[] wasStopped = new boolean[1];
    AgentLaunch launch =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // Locked: it appends to, or sets, pending_text from what it read (qits-1603).
                  AgentWorktree agent =
                      agents
                          .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                          .orElseThrow();
                  applyFacts(agent, request.facts(), null, null);
                  if (trimmed(request.wrapperBranch()) != null
                      && trimmed(request.wrapperBranch()).equals(agent.wrapperBranch)) {
                    // Dispatched again on the branch a release consumed (qits-1605): the agent may
                    // make work that release does not hold, so its item's close alone must not
                    // end it. The next release of the branch records it again.
                    clearConsumed(agent);
                  }
                  if (isDropped(agent.entityStatus)) {
                    // Dispatched again, so no longer dropped (qits-1276). Facts without a status
                    // left the stale word, and the pass would obsolete the agent straight back;
                    // the item's next mark says what it is now. A revive already cleared it in its
                    // own transaction (qits-1562, activeOrRevived); this covers an ACTIVE agent.
                    agent.entityStatus = null;
                  }
                  if (agent.runState == AgentRunState.STOPPED) {
                    // A deliberate press starts it again (qits-1973), as a person's prompt does:
                    // appended after what the machine door left waiting, and back to the scheduler.
                    wasStopped[0] = true;
                    if (instruction != null) {
                      appendTurn(agent, instruction, false);
                    }
                    agent.runState =
                        agent.workspaceId == null ? AgentRunState.QUEUED : AgentRunState.YIELDED;
                    queuedIfSo(agent);
                  } else if (found.revived()) {
                    if (instruction != null) {
                      appendTurn(agent, instruction, false);
                    }
                  } else if (agent.runState == AgentRunState.RUNNING && started.containsKey(id)) {
                    return AgentLaunch.SKIPPED_RUNNING;
                  } else if (instruction != null && agent.pendingText == null) {
                    agent.pendingText = instruction;
                    agent.nudgeCount = 0;
                  }
                  return agent.runState == AgentRunState.QUEUED
                      ? AgentLaunch.QUEUED
                      : AgentLaunch.SCHEDULED;
                });
    AgentWorktree agent = require(id);
    if (wasStopped[0]) {
      audit(agent, "dispatched", DISPATCH_DOOR, AgentRunState.STOPPED, agent.runState);
      if (agent.runState == AgentRunState.QUEUED) {
        // Stopped before it had a workspace: offered a slot now, as a fresh agent is.
        placeQueued();
        agent = require(id);
        launch =
            agent.runState == AgentRunState.QUEUED ? AgentLaunch.QUEUED : AgentLaunch.SCHEDULED;
      }
      bringUp(agent);
      settled(agent);
      kick();
      return new Dispatch(view(agent), false, launch, agent.commissionedTokenSubject);
    }
    if (launch != AgentLaunch.SKIPPED_RUNNING) {
      bringUp(agent);
    }
    kick();
    return new Dispatch(view(agent), false, launch, agent.commissionedTokenSubject);
  }

  /**
   * <b>Say this to the agent working on the item</b>. Never creates an agent: an item nobody
   * dispatched has nobody to tell, and that is answered, not refused. A yielded agent is RUNNING
   * again at once to hear it (D16); a queued one hears it as part of its first turn. A STOPPED one
   * is not started by it (qits-1970): the machine door is how qits-projects relays every comment,
   * phase advance and hand-on, so the turn waits on the row for a person's prompt, a restart or a
   * dispatch of the item (qits-1973).
   *
   * <p>An OBSOLETE agent is told too. A release of its wrapper branch no longer marks an open item's
   * agent OBSOLETE (qits-1605) — only a closed item's — but a closed item can be reopened and go on,
   * and that agent is still the one working on it, with its session.
   */
  public Delivery deliver(String workId, String text, boolean compactFirst) {
    if (trimmed(text) == null) {
      throw new BadRequestException("A turn needs text.");
    }
    Optional<AgentWorktree> found =
        QuarkusTransaction.requiringNew().call(() -> agents.findLiveByWorkId(workId));
    if (found.isEmpty()) {
      return new Delivery(
          null, false, false, false, "No agent works on work item " + workId + "; nothing was said.");
    }
    return deliver(found.get().id, text, compactFirst);
  }

  /**
   * {@link #deliver(UUID, String, boolean, String)} with no caller: the machine form, which leaves a
   * STOPPED agent stopped.
   */
  public Delivery deliver(UUID id, String text, boolean compactFirst) {
    return deliver(id, text, compactFirst, null);
  }

  /**
   * <b>Say this to the agent</b> (epic qits-1667, {@code POST /agents/{id}/prompt}; the work-item
   * form above resolves the item's agent and comes here). A REMOVED agent has nobody to tell: 409.
   * A STOPPED agent told by a person ({@code by} set) goes back to the scheduler as a YIELDED one
   * (QUEUED, when it was stopped before it had a workspace): it starts again with this turn. Told
   * by the machine door ({@code by} null) it stays STOPPED (qits-1970): the turn is appended and
   * waits for a person's prompt, a restart or a dispatch (qits-1973), and the answer is delivered
   * but not launched — a stop that any relayed thread comment undid was no stop at all.
   *
   * @param by the caller's principal, for the audit line; null is the machine door, which logs none
   *     and never starts a STOPPED agent
   * @throws NotFoundException no such agent
   * @throws ConflictException the agent was removed
   */
  public Delivery deliver(UUID id, String text, boolean compactFirst, String by) {
    String said = trimmed(text);
    if (said == null) {
      throw new BadRequestException("A turn needs text.");
    }
    AgentRunState[] before = new AgentRunState[1];
    AgentWorktree agent =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // Locked (qits-1603), as drive's and start's compare-and-clear are: an append
                  // between their read and their write would be cleared with the text it extended.
                  AgentWorktree row =
                      agents
                          .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                          .orElseThrow(() -> new NotFoundException("Agent not found: " + id));
                  if (row.state == AgentState.REMOVED) {
                    throw new ConflictException(
                        "AGENT_REMOVED", "The agent was removed; nothing was said.");
                  }
                  before[0] = row.runState;
                  appendTurn(row, said, compactFirst);
                  if (row.runState == AgentRunState.STOPPED && by != null) {
                    // Back to the scheduler, as a yielded agent is: the resume runs it for this turn.
                    row.runState =
                        row.workspaceId == null ? AgentRunState.QUEUED : AgentRunState.YIELDED;
                    queuedIfSo(row);
                  }
                  return row;
                });
    String agentId = id.toString();
    if (agent.runState == AgentRunState.STOPPED) {
      // The machine door on a stopped agent: nothing is brought up, the turn waits on the row.
      return new Delivery(
          agentId,
          true,
          false,
          false,
          "The agent is STOPPED; this turn waits on it until a person prompts or restarts it,"
              + " or its item is dispatched again.");
    }
    if (by != null) {
      audit(agent, "prompted", by, before[0], agent.runState);
    }
    bringUp(agent);
    kick();
    if (before[0] == AgentRunState.STOPPED) {
      return new Delivery(
          agentId,
          false,
          agent.runState == AgentRunState.QUEUED,
          agent.runState == AgentRunState.YIELDED,
          "The agent was stopped; it starts again with this turn.");
    }
    return switch (agent.runState) {
      case RUNNING ->
          started.containsKey(id)
              ? new Delivery(
                  agentId,
                  true,
                  false,
                  false,
                  "Queued: said at once if the agent is idle, else when its current turn ends,"
                      + " and after "
                      + turnWindowPhrase()
                      + " regardless.")
              : new Delivery(
                  agentId,
                  false,
                  true,
                  false,
                  "The agent starts with this as its turn once its workspace's daemon answers.");
      case YIELDED ->
          new Delivery(
              agentId,
              false,
              false,
              true,
              "The agent had yielded its workspace slot while it waited for input; it runs"
                  + " again and hears this now.");
      case QUEUED ->
          new Delivery(
              agentId,
              false,
              true,
              false,
              "The agent waits for a workspace slot; this is part of its first turn.");
      // Unreachable: a STOPPED agent was answered or handed back to the scheduler above.
      case STOPPED ->
          new Delivery(
              agentId, false, false, false, "The agent was stopped; it starts again with this turn.");
    };
  }

  // --- a person's controls (epic qits-1667) -------------------------------------------------------

  /**
   * <b>Stop the agent</b> ({@code POST /agents/{id}/stop}). Its run state becomes STOPPED, which the
   * scheduler never places, resumes, nudges or drives; a placed agent's harness is stopped on its
   * daemon ({@link AgentDaemon#yield}) — a RUNNING one, and a YIELDED one too, whose harness keeps
   * running since qits-1212 — and its worktree and workspace stay. A QUEUED agent gives up its queue
   * place. A STOPPED agent is a no-op. A daemon that does not answer still leaves the row STOPPED:
   * nothing will start the harness again, and the next start resumes its session. The container is
   * never touched. Only a person's prompt, a restart or a dispatch of its item (qits-1973) starts it
   * again; a turn the machine door delivers waits on the row (qits-1970). A stop is announced as
   * {@link AgentStopped}, once: a STOPPED agent stopped again says nothing.
   *
   * @throws NotFoundException no such agent
   * @throws ConflictException the agent was removed
   */
  public AgentDto stop(UUID id, String by) {
    AgentRunState[] before = new AgentRunState[1];
    AgentWorktree stopped =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  AgentWorktree row = lockedLive(id);
                  before[0] = row.runState;
                  row.runState = AgentRunState.STOPPED;
                  // Its harness is stopped: no longer placed or started, until it resumes (qits-2007).
                  unplaced(row);
                  return row;
                });
    // The row first, so no pass drives the harness the daemon is about to stop.
    started.remove(id);
    pendingSince.remove(id);
    if (before[0] != AgentRunState.STOPPED
        && before[0] != AgentRunState.QUEUED
        && stopped.workspaceId != null) {
      AgentDaemon.Outcome outcome = yieldOnDaemon(stopped);
      if (outcome == AgentDaemon.Outcome.UNREACHABLE) {
        LOG.warnf(
            "Agent %s is STOPPED, but workspace %s's daemon did not stop its harness: no daemon"
                + " answered",
            id,
            stopped.workspaceId);
      }
    }
    audit(stopped, "stopped", by, before[0], AgentRunState.STOPPED);
    if (before[0] != AgentRunState.STOPPED) {
      announce(
          new AgentStopped(
              stopped.id.toString(),
              stopped.workId,
              idOf(stopped.workspaceId),
              stopped.repositoryId,
              by,
              before[0].name(),
              Instant.now()));
      settled(stopped);
    }
    return view(require(id));
  }

  /**
   * <b>Restart the agent</b> ({@code POST /agents/{id}/restart}). A RUNNING agent's harness is
   * stopped on its daemon and started again by the next pass, resuming its session (the start
   * carries {@code agent.sessionId}). A STOPPED or YIELDED agent goes back to the scheduler as
   * YIELDED (QUEUED, when it has no workspace), through the resume path, so the placement rules
   * hold: it is started again, and runs once it has something to hear.
   *
   * @throws NotFoundException no such agent
   * @throws ConflictException the agent was removed, or is QUEUED: not started yet
   * @throws DomainException 503: a RUNNING agent's daemon does not answer
   */
  public AgentDto restart(UUID id, String by) {
    AgentWorktree agent = require(id);
    if (agent.state == AgentState.REMOVED) {
      throw removed();
    }
    switch (agent.runState) {
      case QUEUED ->
          throw new ConflictException(
              "AGENT_NOT_STARTED", "The agent is not started yet; there is nothing to restart.");
      case RUNNING -> {
        if (agent.workspaceId == null || yieldOnDaemon(agent) == AgentDaemon.Outcome.UNREACHABLE) {
          throw unreachable(agent);
        }
        // The next pass starts it again: the drive's start resumes agent.sessionId.
        started.remove(id);
        // STARTING again until that start (qits-2007).
        QuarkusTransaction.requiringNew()
            .run(() -> agents.findByIdOptional(id).ifPresent(row -> row.startedAt = null));
        audit(agent, "restarted", by, AgentRunState.RUNNING, AgentRunState.RUNNING);
      }
      case STOPPED, YIELDED -> {
        AgentRunState[] before = new AgentRunState[1];
        AgentWorktree row =
            QuarkusTransaction.requiringNew()
                .call(
                    () -> {
                      AgentWorktree locked = lockedLive(id);
                      before[0] = locked.runState;
                      if (locked.runState == AgentRunState.STOPPED
                          || locked.runState == AgentRunState.YIELDED) {
                        locked.runState =
                            locked.workspaceId == null
                                ? AgentRunState.QUEUED
                                : AgentRunState.YIELDED;
                        queuedIfSo(locked);
                      }
                      return locked;
                    });
        audit(row, "restarted", by, before[0], row.runState);
        bringUp(row);
        settled(row);
      }
      default -> throw new IllegalStateException("run state " + agent.runState);
    }
    kick();
    return view(require(id));
  }

  /**
   * <b>Yield the agent's slot</b> ({@code POST /agents/{id}/yield}): the scheduler's own yield
   * ({@link #writeYield}) — RUNNING becomes YIELDED, the slot is free at once, and the harness keeps
   * running (qits-1212). Resumable: anything it should hear brings it back, as for any yield.
   *
   * @throws NotFoundException no such agent
   * @throws ConflictException the agent is not RUNNING
   */
  public AgentDto yieldSlot(UUID id, String by) {
    AgentWorktree agent = require(id);
    if (agent.state == AgentState.REMOVED
        || agent.runState != AgentRunState.RUNNING
        || !writeYield(id)) {
      AgentWorktree now = require(id);
      throw new ConflictException(
          "AGENT_NOT_RUNNING",
          "Only a running agent yields; this one is "
              + (now.state == AgentState.REMOVED ? "REMOVED" : now.runState)
              + ".");
    }
    audit(agent, "yielded", by, AgentRunState.RUNNING, AgentRunState.YIELDED);
    announce(
        new AgentYielded(
            agent.id.toString(),
            agent.workId,
            idOf(agent.workspaceId),
            agent.repositoryId,
            Instant.now()));
    settled(agent);
    kick();
    return view(require(id));
  }

  /**
   * <b>Interrupt the agent's turn</b> ({@code POST /agents/{id}/interrupt}): ESC into its running
   * TERMINAL harness, as a person at the terminal would press it. Never changes its run state.
   *
   * @throws NotFoundException no such agent
   * @throws ConflictException no running session, or the daemon refused (its own sentence), or the
   *     daemon predates the route
   * @throws DomainException 503: the daemon does not answer
   */
  public Interrupt interrupt(UUID id, String by) {
    AgentWorktree agent = require(id);
    if (agent.state == AgentState.REMOVED
        || agent.runState != AgentRunState.RUNNING
        || agent.commandId == null
        || agent.workspaceId == null) {
      throw new ConflictException(
          "AGENT_NOT_RUNNING",
          "The agent has no running session (runState "
              + (agent.state == AgentState.REMOVED ? "REMOVED" : agent.runState)
              + ").");
    }
    if (!daemon.isResolvable()) {
      throw unreachable(agent);
    }
    AgentDaemon.Interrupted answer = daemon.get().interrupt(agent.workspaceId, id.toString());
    switch (answer.outcome()) {
      case OK -> {}
      case REFUSED -> throw new ConflictException("AGENT_NOT_INTERRUPTIBLE", answer.detail());
      case UNKNOWN_AGENT ->
          throw new ConflictException(
              "AGENT_NOT_INTERRUPTIBLE",
              "The agent's workspace daemon does not know it: it has no running harness.");
      default -> throw unreachable(agent);
    }
    audit(agent, "interrupted", by, agent.runState, agent.runState);
    return new Interrupt(id.toString(), true, "ESC was sent to the agent's harness.");
  }

  /**
   * The caller must be the agent itself: {@code subject} is its token's subject, and the agent's
   * own credential states the same one (epic qits-1667, the yield door's "own agent").
   *
   * @throws NotFoundException no such agent
   * @throws ForbiddenException another agent's credential, or none
   */
  public void requireOwnAgent(UUID id, String subject) {
    AgentWorktree agent = require(id);
    if (subject == null
        || agent.commissionedTokenSubject == null
        || !subject.equals(agent.commissionedTokenSubject)) {
      throw new ForbiddenException(
          "An agent may yield only its own slot; this credential is not agent " + id + "'s.");
    }
  }

  /** The agent's row, locked, for a door that writes it; a REMOVED one is a 409. */
  private AgentWorktree lockedLive(UUID id) {
    AgentWorktree row =
        agents
            .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
            .orElseThrow(() -> new NotFoundException("Agent not found: " + id));
    if (row.state == AgentState.REMOVED) {
      throw removed();
    }
    return row;
  }

  private static ConflictException removed() {
    return new ConflictException("AGENT_REMOVED", "The agent was removed.");
  }

  private static DomainException unreachable(AgentWorktree agent) {
    return new DomainException(
        503,
        "AGENT_DAEMON_UNREACHABLE",
        "The agent's workspace daemon does not answer"
            + (agent.workspaceId == null ? "" : " (workspace " + agent.workspaceId + ")")
            + "; try again once it is connected.");
  }

  /** The daemon's yield of a placed agent: its harness stops, its worktree stays. */
  private AgentDaemon.Outcome yieldOnDaemon(AgentWorktree agent) {
    if (!daemon.isResolvable() || agent.workspaceId == null) {
      return AgentDaemon.Outcome.UNREACHABLE;
    }
    return daemon.get().yield(agent.workspaceId, agent.id.toString());
  }

  /** What a control door changed is shown: the workspace's agents, and the agent's attention. */
  private void settled(AgentWorktree agent) {
    if (agent.workspaceId != null) {
      changePublisher.fire(agent.repositoryId, agent.workspaceId, WorkspaceChangeHint.Topic.AGENTS);
    }
    attentions.reevaluate(agent.id);
  }

  /** The one INFO line every write door of an agent logs (epic qits-1667). */
  private static void audit(
      AgentWorktree agent, String verb, String by, AgentRunState before, AgentRunState after) {
    LOG.infof(
        "Agent %s %s by %s (workspace %s, runState %s -> %s)",
        agent.id, verb, by == null ? "an unnamed caller" : by, agent.workspaceId, before, after);
  }

  /**
   * {@code turnWindowMs} as a phrase for {@link #deliver}'s detail: whole minutes, rounded up, or
   * whole seconds (rounded up) under one minute.
   */
  private String turnWindowPhrase() {
    if (turnWindowMs < 60_000) {
      long seconds = (turnWindowMs + 999) / 1000;
      return seconds + (seconds == 1 ? " second" : " seconds");
    }
    long minutes = (turnWindowMs + 59_999) / 60_000;
    return minutes + (minutes == 1 ? " minute" : " minutes");
  }

  /**
   * {@code said} becomes part of what the agent has still to hear, after anything already pending.
   * The scheduler says it whatever the agent's run state: once a running agent is not BUSY (at
   * once if it already is not), as the resume of a yielded one (D16), as part of a queued one's
   * first turn. Called inside a transaction, on a managed row.
   */
  private void appendTurn(AgentWorktree row, String said, boolean compactFirst) {
    row.pendingText = row.pendingText == null ? said : row.pendingText + "\n\n" + said;
    row.pendingCompact = row.pendingCompact || (compactFirst && compactBeforeTurn);
    // A turn that is not a nudge: a later quiet period earns a fresh nudge (qits-1460).
    row.nudgeCount = 0;
  }

  /**
   * Store the work item's title, status word and blocked flag on its agent, and tell a running
   * harness live. The facts are what the daemon names the session after, and the status is what
   * the cleanup sweep reads (VERIFIED, DONE or DROPPED, D4). {@code blockedBy} is the subject that
   * set an explicit block, where qits-projects names one (qits-1511): stored as {@code
   * blockAuthor}, which {@link #nudgeable} reads.
   */
  public EntityMark markEntity(
      String workId, EntityFacts facts, String blockSource, String blockedBy) {
    return mark(workId, facts, blockSource, blockedBy, false);
  }

  /** {@link #markEntity} for the blocked flag alone; title and status stay. */
  public EntityMark markBlocked(
      String workId, boolean blocked, String blockSource, String blockedBy) {
    return mark(workId, new EntityFacts(null, null, blocked), blockSource, blockedBy, true);
  }

  /**
   * Applied to every non-REMOVED agent of the item (ACTIVE and every OBSOLETE one), not only the
   * one {@link AgentWorktreeRepository#findLiveByWorkId} would answer with: an item with two
   * OBSOLETE agents must not leave the older one's facts frozen. The answer and the live daemon
   * notification still name the primary row — ACTIVE, else the newest OBSOLETE — the same row
   * {@code findLiveByWorkId} picks.
   *
   * <p>A REMOVED agent of the item gets the same facts written to its row (qits-1779: {@code GET
   * …/agents/{id}} used to keep a removed agent's {@code entityStatus} frozen at whatever it last
   * saw while live, so an agent removed as VERIFIED still read VERIFIED long after its item went
   * DONE). It is written in the same transaction as the live rows, but takes no further part below:
   * it is not in {@code stored}, so it is never the primary row, never reevaluated for attention,
   * never the target of a daemon call, and never counted toward {@code applied} — a REMOVED agent
   * triggers no daemon call and no announcement, only a row update.
   */
  private EntityMark mark(
      String workId, EntityFacts facts, String blockSource, String blockedBy, boolean blockedOnly) {
    List<AgentWorktree> stored =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  List<AgentWorktree> live = agents.findLiveAllByWorkId(workId);
                  for (AgentWorktree agent : live) {
                    applyMark(agent, facts, blockSource, blockedBy, blockedOnly);
                  }
                  for (AgentWorktree removed : agents.findRemovedByWorkId(workId)) {
                    applyMark(removed, facts, blockSource, blockedBy, blockedOnly);
                  }
                  return live;
                });
    if (stored.isEmpty()) {
      return new EntityMark(null, false);
    }
    // A block, its end or a status between phases moves what the agent needs a person for.
    attentions.reevaluate(stored.stream().map(a -> a.id).toList());
    AgentWorktree agent = stored.get(0);
    boolean applied = false;
    if (agent.workspaceId != null && started.containsKey(agent.id) && daemon.isResolvable()) {
      applied =
          daemon
                  .get()
                  .entity(
                      agent.workspaceId,
                      agent.id.toString(),
                      new EntityFacts(
                          agent.entityTitle,
                          agent.entityStatus,
                          Boolean.TRUE.equals(agent.entityBlocked)),
                      agent.blockSource)
              == AgentDaemon.Outcome.OK;
    }
    kick();
    return new EntityMark(agent.id.toString(), applied);
  }

  /**
   * A release deleted {@code branch} of {@code repositoryId}: every ACTIVE agent whose wrapper
   * branch it is records that the branch was consumed, and by which release ({@code
   * branchConsumedAt}, {@code consumedVersion}, {@code consumedCommit}). A branch an agent merely
   * pushed, in a submodule, marks nobody. The release alone does not end the agent (qits-1605): the
   * wrapper repository can release before the item's other repositories do, and before the item is
   * VERIFIED, and an agent made OBSOLETE then lost its waits, its wakes and its nudges while it still
   * worked. So only an agent whose item is already closed (VERIFIED, DONE or DROPPED) is marked
   * OBSOLETE here (D4); the others stay ACTIVE, and the pass makes them OBSOLETE once their item
   * closes ({@link #obsoleteReleasedClosed}). Nothing is removed here; the cleanup sweep does that
   * once the agent is idle. A DROPPED item's agent is made OBSOLETE without any release ({@link
   * #obsoleteDropped}).
   *
   * <p>{@code resolved} is true whenever an ACTIVE agent owned the branch, made OBSOLETE or not;
   * {@code agentIds} names only those made OBSOLETE by this call. A workspace of the old model
   * standing on the branch is resolved as before (the drain, D20) when no agent owned it.
   */
  public Resolution resolveReleasedBranch(
      String repositoryId, String branch, String target, String commit, String result) {
    if (branch == null || branch.isBlank()) {
      throw new BadRequestException("A branch is required to resolve a released branch.");
    }
    String version = trimmed(target);
    String sha = trimmed(commit);
    record Consumed(List<AgentObsolete> obsolete, List<String> open) {}
    Consumed consumed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Instant now = Instant.now();
                  List<AgentObsolete> out = new ArrayList<>();
                  List<String> open = new ArrayList<>();
                  for (AgentWorktree agent : agents.findActiveByWrapperBranch(repositoryId, branch)) {
                    agent.branchConsumedAt = now;
                    agent.consumedVersion = version;
                    agent.consumedCommit = sha;
                    if (!isClosed(agent.entityStatus)) {
                      open.add(agent.id.toString());
                      continue;
                    }
                    agent.state = AgentState.OBSOLETE;
                    agent.obsoleteAt = now;
                    // The release's own words (`result`) are not on the wire: only its refs.
                    out.add(
                        new AgentObsolete(
                            agent.id.toString(),
                            agent.workId,
                            idOf(agent.workspaceId),
                            agent.repositoryId,
                            branch,
                            version,
                            sha,
                            now));
                  }
                  return new Consumed(out, open);
                });
    List<String> marked = consumed.obsolete().stream().map(AgentObsolete::agentId).toList();
    if (!consumed.open().isEmpty()) {
      LOG.infof(
          "Release %s consumed branch '%s' of %s: agents %s stay active, their items are open",
          target, branch, repositoryId, consumed.open());
    }
    if (!marked.isEmpty()) {
      LOG.infof(
          "Release %s consumed branch '%s' of %s: agents %s are obsolete",
          target, branch, repositoryId, marked);
      consumed.obsolete().forEach(this::announce);
    }
    if (!marked.isEmpty() || !consumed.open().isEmpty()) {
      kick();
      return new Resolution(true, marked);
    }
    boolean legacy =
        workspaces.resolveReleasedBranch(repositoryId, branch, target, commit, result).resolved();
    return new Resolution(legacy, List.of());
  }

  /**
   * As {@link #discard(UUID, boolean, String)}, with no caller named ({@code discardedBy} null).
   */
  public AgentDto discard(UUID id, boolean force) {
    return discard(id, force, null);
  }

  /**
   * A person removes an agent now (the agent page's discard). A busy harness refuses with 409
   * unless {@code force} (qits-1238); leftover work refuses with 409 and the cleanup check, unless
   * {@code force}; an unreachable daemon refuses too, unless {@code force}. A daemon that answers
   * it does not know the agent has nothing left to remove: no refusal (qits-1233).
   *
   * @param discardedBy the discarding caller's own principal — a person or the project's delivery
   *     desk — named on the {@link AgentRemoved} this writes; null when unknown
   */
  public AgentDto discard(UUID id, boolean force, String discardedBy) {
    AgentWorktree agent = require(id);
    if (agent.state == AgentState.REMOVED) {
      return view(agent);
    }
    boolean harnessStopped = false;
    if (agent.workspaceId != null && daemon.isResolvable()) {
      AgentDaemon port = daemon.get();
      AgentDaemon.CleanupAnswer answer = worktrees.check(agent.workspaceId, id.toString());
      if (!force) {
        if (!answer.isFound() && !answer.isUnknownAgent()) {
          throw new ConflictException(
              "AGENT_DAEMON_UNREACHABLE",
              "The agent's workspace daemon does not answer, so its worktrees cannot be checked;"
                  + " discard with force to remove the agent anyway.");
        }
        if (answer.isFound() && answer.check().busy()) {
          throw new ConflictException(
              "AGENT_BUSY",
              "The agent's harness is still working in the background (a subagent, a monitor or a"
                  + " background shell); discard with force to stop it anyway.");
        }
        if (answer.isFound() && !answer.check().clean()) {
          throw new ConflictException(
              "AGENT_HAS_LEFTOVER_WORK",
              "The agent's worktrees hold work that never reached the git host: "
                  + describe(answer.check())
                  + ". Discard with force to throw it away.");
        }
      }
      if (answer.isFound()) {
        harnessStopped =
            port.remove(agent.workspaceId, id.toString(), true) == AgentDaemon.Outcome.OK;
      }
    }
    markRemoved(id, AgentRemoved.DISCARDED, harnessStopped, "discarded by a person", discardedBy);
    kick();
    return view(require(id));
  }

  // --- the reads ----------------------------------------------------------------------------------

  public AgentDto get(UUID id) {
    return view(require(id));
  }

  public List<AgentDto> list(String workId, Long workspaceId, AgentState state) {
    return list(workId, workspaceId, state, null);
  }

  /**
   * The listing door: each filter optional. {@code projectId} (epic qits-1681) keeps the agents
   * whose repository is that project's, each distinct repository's project asked once (and
   * remembered: a repository never changes project); a repository whose project cannot be named is
   * in no project.
   */
  public List<AgentDto> list(String workId, Long workspaceId, AgentState state, String projectId) {
    List<AgentWorktree> rows =
        QuarkusTransaction.requiringNew().call(() -> agents.search(workId, workspaceId, state));
    if (projectId != null && !projectId.isBlank()) {
      String wanted = projectId.trim();
      Map<String, Boolean> inProject = new HashMap<>();
      rows =
          rows.stream()
              .filter(
                  a ->
                      inProject.computeIfAbsent(
                          a.repositoryId, repo -> wanted.equals(waits.projectOf(repo))))
              .toList();
    }
    return views(rows);
  }

  /**
   * The live (not REMOVED) agents placed in this workspace row, oldest first, viewed as {@link
   * #list} views them — waits and attention included (qits-1745). 404 for a row that does not
   * exist; a resolved row answers whatever live agents still name it.
   */
  public List<AgentDto> listLiveInWorkspace(Long workspaceRowId) {
    List<AgentWorktree> rows =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  if (workspaceRowId == null
                      || workspaceRepository.findByIdOptional(workspaceRowId).isEmpty()) {
                    throw new NotFoundException("Workspace not found: " + workspaceRowId);
                  }
                  return agents.findLiveByWorkspace(workspaceRowId);
                });
    return views(rows);
  }

  /** Every agent of these work items, whatever its state, newest first. */
  public List<AgentDto> referencing(Collection<String> workIds) {
    List<AgentWorktree> rows =
        QuarkusTransaction.requiringNew().call(() -> agents.findByWorkIds(workIds));
    return views(rows);
  }

  /**
   * The project of the work item's ACTIVE agent (qits-1493): what {@code
   * AgentDispatchController.deliver} binds a {@code qits:desk} caller to, so that the delivery desk
   * may prompt only the agents of its own project. Empty when the item has no ACTIVE agent — not a
   * refusal, since the door answers such a call with {@code agentId: null} rather than a 403. An
   * ACTIVE agent whose project cannot be resolved answers the empty string, which no token's
   * {@code project} claim matches: the binding fails closed rather than reading it as no agent.
   */
  public Optional<String> projectOfActiveAgent(String workId) {
    Optional<AgentWorktree> active =
        QuarkusTransaction.requiringNew().call(() -> agents.findActiveByWorkId(workId));
    return active.map(
        agent -> {
          String project = projectOf(agent.repositoryId);
          return project == null ? "" : project;
        });
  }

  /** Every agent that is not REMOVED, for the work views. */
  public List<AgentWorktree> rowsByWorkIds(Collection<String> workIds) {
    return QuarkusTransaction.requiringNew().call(() -> agents.findByWorkIds(workIds));
  }

  /**
   * The placed ACTIVE agents, oldest first, in the work views' shape ({@code /work/workspaces}, the
   * landing app's pact): one entry per agent, carrying its workspace's row id and label.
   */
  public List<WorkItemWorkspaceDto> openWorkItemViews() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                workItemViews(
                    agents.findPlacedLive().stream()
                        .filter(a -> a.state == AgentState.ACTIVE)
                        .toList()));
  }

  /** Every placed agent of one work item ({@code workRef}: its id or qualified id), newest first. */
  public List<WorkItemWorkspaceDto> workItemViews(String workRef) {
    return QuarkusTransaction.requiringNew()
        .call(() -> workItemViews(agents.findPlacedByWorkRef(workRef)));
  }

  private List<WorkItemWorkspaceDto> workItemViews(List<AgentWorktree> rows) {
    List<WorkItemWorkspaceDto> out = new ArrayList<>();
    for (AgentWorktree agent : rows) {
      Workspace workspace = workspaceRepository.findById(agent.workspaceId);
      if (workspace == null) {
        continue;
      }
      String status =
          switch (agent.state) {
            case ACTIVE -> WorkspaceStatus.ACTIVE.name();
            case OBSOLETE -> WorkspaceStatus.INTEGRATED.name();
            case REMOVED ->
                agent.obsoleteAt != null
                    ? WorkspaceStatus.INTEGRATED.name()
                    : WorkspaceStatus.ABANDONED.name();
          };
      Instant resolvedAt = agent.state == AgentState.ACTIVE ? null : (agent.removedAt != null ? agent.removedAt : agent.obsoleteAt);
      out.add(
          new WorkItemWorkspaceDto(
              workspace.id,
              agent.workId,
              agent.entityId,
              agent.repositoryId,
              workspace.workspaceId,
              agent.wrapperBranch,
              status,
              workspace.runtimeStatus == null ? null : workspace.runtimeStatus.name(),
              agent.createdAt,
              resolvedAt));
    }
    return out;
  }

  // --- what the daemons report --------------------------------------------------------------------

  /**
   * An activity frame for one agent: the activity time, the waiting state and the session. A flip
   * of the waiting state is relayed to qits-projects (qits-895), which derives the item's BLOCKED
   * from it; the relay is now per agent and stored, so a reconnect does not repeat it. The BUSY
   * frame of a typed turn's {@code UserPromptSubmit} is the flip that ends a wait: typing the turn
   * ({@link #drive}, a wait's wake) does not clear {@code waitingSince} (qits-1511). A YIELDED
   * agent that works again (a person typed in its terminal) is RUNNING again, so it counts as
   * holding its slot.
   *
   * <p>A frame counts only from the daemon of the workspace the agent is placed in. Another
   * workspace's daemon cannot change this agent's row.
   *
   * <p>A waiting frame of a harness the platform ended itself is no wait (qits-2809, {@link
   * #endedByThePlatform}): a stop writes STOPPED and a yield YIELDED before the daemon ends the
   * harness, whose {@code SessionEnd} hook (or the daemon's {@code Killed}/{@code OomKilled})
   * then read as "ended its turn with nothing in flight" — and the item said the agent waited for
   * a person. Such a frame sets no {@code waitingSince} and relays nothing; a {@code
   * waitingSince} an earlier frame set stays. A RUNNING agent's {@code Stop} is the real wait and
   * counts as ever.
   */
  public void onActivity(
      Long workspaceId,
      String agentId,
      Boolean awaitingInput,
      String sessionId,
      String hookEvent,
      long at) {
    UUID id = parse(agentId);
    if (id == null) {
      return;
    }
    Instant when = at > 0 ? Instant.ofEpochMilli(at) : Instant.now();
    AtomicBoolean busyAgain = new AtomicBoolean();
    AgentResumed[] wokeUp = new AgentResumed[1];
    String[] relay =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  AgentWorktree agent = agents.findById(id);
                  if (agent == null
                      || agent.state == AgentState.REMOVED
                      || !Objects.equals(agent.workspaceId, workspaceId)) {
                    return null;
                  }
                  agent.lastActivityAt = when;
                  if (Boolean.FALSE.equals(awaitingInput)
                      && agent.runState == AgentRunState.YIELDED
                      && agent.workspaceId != null) {
                    agent.runState = AgentRunState.RUNNING;
                    placedIfNot(agent, when);
                    busyAgain.set(true);
                    wokeUp[0] = resumed(agent, AgentResumed.WORKS_AGAIN, when);
                    LOG.infof("Agent %s works again in workspace %s", agent.id, agent.workspaceId);
                  }
                  if (sessionId != null && !sessionId.isBlank()) {
                    agent.sessionId = sessionId;
                  }
                  if (awaitingInput == null) {
                    return null;
                  }
                  if (awaitingInput && endedByThePlatform(agent, hookEvent)) {
                    // No opinion (qits-2809): the harness the platform ended is no person's wait.
                    LOG.debugf(
                        "Agent %s's %s frame on a %s row is no wait",
                        agent.id,
                        hookEvent,
                        agent.runState);
                    return null;
                  }
                  boolean was = agent.waitingSince != null;
                  if (awaitingInput.booleanValue() == was) {
                    return null;
                  }
                  agent.waitingSince = awaitingInput ? when : null;
                  return new String[] {agent.workId, idOf(agent.workspaceId), agent.repositoryId};
                });
    if (wokeUp[0] != null) {
      announce(wokeUp[0]);
    }
    if (relay != null) {
      // With an OPEN wait, a waiting agent is reported as waiting on it (qits-1153, W5).
      waits.relayActivity(relay[0], id, awaitingInput, hookEvent, sessionId, when);
      // The same flip, announced (epic qits-1681); never on a frame that flipped nothing.
      announce(
          new AgentActivityChanged(
              id.toString(),
              relay[0],
              relay[1],
              relay[2],
              waits.projectOf(relay[2]),
              activityWord(id, awaitingInput),
              awaitingInput ? when : null,
              when));
      // Waiting for input starts IDLE_NO_WAIT's clock; working again ends it.
      attentions.reevaluate(id);
    }
    if (Boolean.TRUE.equals(awaitingInput) || busyAgain.get()) {
      kick();
    }
  }

  /**
   * The hooks and daemon causes a waiting frame of an ending harness names (qits-2809): Claude
   * Code's {@code SessionEnd}, and the kill a capability-7 daemon reports itself — {@code
   * Killed}/{@code OomKilled} as {@code WorkspaceDaemonRegistry} reads them, and the upper-case
   * {@code KILLED}/{@code OOM_KILLED} spelling too, so neither form of the word slips through.
   */
  private static final Set<String> HARNESS_END_CAUSES =
      Set.of("SessionEnd", "Killed", "OomKilled", "KILLED", "OOM_KILLED");

  /**
   * A waiting frame naming {@code hookEvent} on {@code agent}'s row is the end of a harness the
   * platform ended itself (qits-2809): a {@link #HARNESS_END_CAUSES} cause on a STOPPED or YIELDED
   * row, which a stop or a yield wrote before the daemon ended the harness.
   */
  private static boolean endedByThePlatform(AgentWorktree agent, String hookEvent) {
    return hookEvent != null
        && HARNESS_END_CAUSES.contains(hookEvent)
        && (agent.runState == AgentRunState.STOPPED || agent.runState == AgentRunState.YIELDED);
  }

  /**
   * An agent's harness ended in {@code workspaceId}'s container, as its daemon reported it:
   * announced as {@link AgentHarnessExited}. An agent this service does not know is not announced.
   * {@code stoppedBy} is one of that event's words. {@code remoteSession}/{@code remoteArchive}
   * (qits-1779) are the daemon frame's own, both null for a harness that ran without claude.ai
   * Remote Control or a daemon older than capability 14.
   *
   * <p>A harness that died unasked under a RUNNING row is put back (qits-2809, {@link
   * #diedUnasked}): it used to be announced and nothing else, so a killed harness left its agent
   * RUNNING with nothing running, never resumed. Unasked is {@code KILLED}, or {@code SELF} with a
   * non-zero exit code; the daemon's own {@code DAEMON_YIELD}/{@code DAEMON_REMOVE} never are, and
   * neither is a clean exit. The row is written as {@link #restart} writes a stopped one — YIELDED,
   * forgotten as started, so the next pass's {@link #ensureStarted} starts the harness again on
   * its {@code sessionId} — and a {@code waitingSince} its last frame set is cleared and relayed
   * as over ({@link #CAUSE_HARNESS_DIED}), as {@link #onActivity} relays a flip. A STOPPED,
   * YIELDED, QUEUED or REMOVED row is not touched. A second unasked death of the same session
   * within {@link #unaskedExitRequeueWindow} is left as it is, with a WARN.
   */
  public void onHarnessExited(
      Long workspaceId,
      String agentId,
      String commandId,
      String status,
      Integer exitCode,
      String stoppedBy,
      long at,
      String remoteSession,
      String remoteArchive) {
    UUID id = parse(agentId);
    if (id == null) {
      return;
    }
    AgentWorktree agent = QuarkusTransaction.requiringNew().call(() -> agents.findById(id));
    if (agent == null) {
      return;
    }
    announce(
        new AgentHarnessExited(
            agent.id.toString(),
            agent.workId,
            idOf(workspaceId),
            agent.repositoryId,
            commandId,
            status,
            exitCode,
            stoppedBy,
            remoteSession,
            remoteArchive,
            at > 0 ? Instant.ofEpochMilli(at) : Instant.now()));
    if (agent.runState == AgentRunState.RUNNING
        && agent.state != AgentState.REMOVED
        && Objects.equals(agent.workspaceId, workspaceId)
        && unasked(stoppedBy, exitCode)) {
      diedUnasked(id, workspaceId, stoppedBy, exitCode);
    }
  }

  /** {@code stoppedBy} and {@code exitCode} say nobody asked the harness to end (qits-2809). */
  private static boolean unasked(String stoppedBy, Integer exitCode) {
    return AgentHarnessExited.KILLED.equals(stoppedBy)
        || (AgentHarnessExited.SELF.equals(stoppedBy) && exitCode != null && exitCode != 0);
  }

  /**
   * {@link #onHarnessExited}'s put-back of a RUNNING agent whose harness died unasked (qits-2809),
   * re-checked on the locked row: still RUNNING in {@code workspaceId}, and not put back for the
   * same session within {@link #unaskedExitRequeueWindow}.
   */
  private void diedUnasked(UUID id, Long workspaceId, String stoppedBy, Integer exitCode) {
    Instant now = Instant.now();
    String[] relay = new String[4];
    AgentWorktree row =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  AgentWorktree locked =
                      agents
                          .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                          .orElse(null);
                  if (locked == null
                      || locked.state == AgentState.REMOVED
                      || locked.runState != AgentRunState.RUNNING
                      || !Objects.equals(locked.workspaceId, workspaceId)) {
                    return null;
                  }
                  UnaskedExit last = unaskedExits.get(id);
                  if (last != null
                      && Objects.equals(last.sessionId(), locked.sessionId)
                      && last.at().plus(unaskedExitRequeueWindow).isAfter(now)) {
                    LOG.warnf(
                        "Agent %s's harness died unasked again (%s, exit %s) on session %s within %s"
                            + " of the last put-back: left RUNNING, not put back again",
                        id,
                        stoppedBy,
                        exitCode,
                        locked.sessionId,
                        unaskedExitRequeueWindow);
                    return null;
                  }
                  unaskedExits.put(id, new UnaskedExit(locked.sessionId, now));
                  locked.runState = AgentRunState.YIELDED;
                  if (locked.waitingSince != null) {
                    locked.waitingSince = null;
                    relay[0] = locked.workId;
                    relay[1] = idOf(locked.workspaceId);
                    relay[2] = locked.repositoryId;
                    relay[3] = locked.sessionId;
                  }
                  return locked;
                });
    if (row == null) {
      return;
    }
    // The next pass starts it again on its session (ensureStarted), as after a restart.
    started.remove(id);
    pendingSince.remove(id);
    audit(
        row,
        "put back on its session: its harness died unasked (" + stoppedBy + ", exit " + exitCode + ")",
        "the platform",
        AgentRunState.RUNNING,
        AgentRunState.YIELDED);
    if (relay[0] != null) {
      waits.relayActivity(relay[0], id, false, CAUSE_HARNESS_DIED, relay[3], now);
      announce(
          new AgentActivityChanged(
              id.toString(),
              relay[0],
              relay[1],
              relay[2],
              waits.projectOf(relay[2]),
              activityWord(id, false),
              null,
              now));
    }
    settled(row);
    kick();
  }

  /**
   * The daemon pushed {@code branch} of the repository it names {@code repositoryName} (the git
   * host's name, D22): mapped to the repository id through the agent's project and recorded.
   */
  public void onBranchPushed(String agentId, String repositoryName, String branch, String sha) {
    UUID id = parse(agentId);
    if (id == null || repositoryName == null || branch == null || branch.isBlank()) {
      return;
    }
    PendingPush push = new PendingPush(id, repositoryName, branch, sha, Instant.now());
    if (!recordPush(push)) {
      unresolvedPushes.add(push);
    }
  }

  /**
   * Record one push. False when qits-projects did not answer the name lookup: the push is then tried
   * again on the next pass, because a lost push is a branch missing from the agent's listed
   * branches.
   */
  private boolean recordPush(PendingPush push) {
    AgentWorktree agent = QuarkusTransaction.requiringNew().call(() -> agents.findById(push.agentId()));
    if (agent == null) {
      LOG.debugf("A push was reported for unknown agent %s", push.agentId());
      return true;
    }
    String repositoryId;
    try {
      repositoryId = repositoryIdOf(agent.repositoryId, push.repositoryName());
    } catch (RuntimeException registryDidNotAnswer) {
      LOG.infof(
          "Could not map repository %s of agent %s's push of '%s' yet (%s); trying again",
          push.repositoryName(), push.agentId(), push.branch(), registryDidNotAnswer.getMessage());
      return false;
    }
    if (repositoryId == null) {
      LOG.warnf(
          "Agent %s pushed '%s' of a repository named %s, which its project does not list; not"
              + " recorded",
          push.agentId(), push.branch(), push.repositoryName());
      return true;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                agentBranches.upsert(
                    push.agentId(), repositoryId, push.branch(), push.sha(), push.pushedAt()));
    changePublisher.fire(agent.repositoryId, agent.workspaceId, WorkspaceChangeHint.Topic.AGENTS);
    return true;
  }

  /** Step 0: the pushes whose repository qits-projects could not name before, tried again. */
  void retryPushes() {
    int pending = unresolvedPushes.size();
    Instant giveUpBefore = Instant.now().minus(PUSH_RETRY_LIMIT);
    for (int i = 0; i < pending; i++) {
      PendingPush push = unresolvedPushes.poll();
      if (push == null) {
        return;
      }
      if (recordPush(push)) {
        continue;
      }
      if (push.pushedAt().isBefore(giveUpBefore)) {
        LOG.warnf(
            "Gave up mapping repository %s of agent %s's push of '%s' after %s; not recorded",
            push.repositoryName(), push.agentId(), push.branch(), PUSH_RETRY_LIMIT);
      } else {
        unresolvedPushes.add(push);
      }
    }
  }

  /**
   * A workspace's daemon connected or went: its placed agents are started again on the next pass,
   * the RUNNING ones and the YIELDED ones alike (qits-1212), a YIELDED one with no turn.
   */
  public void onDaemonConnection(Long workspaceRowId) {
    started.values().removeIf(row -> Objects.equals(row, workspaceRowId));
    slotStarts.remove(workspaceRowId);
    kick();
  }

  /**
   * A workspace's start ended other than by a launch — among others a target workspace whose daemon
   * never dialed home is FAILED (qits-1233). A pass now, so {@link #drive} takes its agents out of
   * it on the next pass rather than on the next timer. After the firing transaction committed.
   */
  void onUnqueued(@Observes(during = TransactionPhase.AFTER_SUCCESS) WorkspaceUnqueued unqueued) {
    kick();
  }

  /** What a fresh process knows: no agent started anywhere. Tests stand for a service restart with it. */
  void forgetStarted() {
    started.clear();
  }

  /**
   * The id of repository {@code name} in the wrapper's project, or null when it lists none. Throws
   * when qits-projects does not answer.
   */
  private String repositoryIdOf(String wrapperId, String name) {
    RepositoryLookup.RepositoryView wrapper = repositories.find(wrapperId).orElse(null);
    if (wrapper == null) {
      return null;
    }
    if (name.equals(wrapper.name())) {
      return wrapper.id();
    }
    if (wrapper.projectId() == null) {
      return null;
    }
    return repositories.listByProject(wrapper.projectId()).stream()
        .filter(r -> name.equals(r.name()))
        .map(RepositoryLookup.RepositoryView::id)
        .findFirst()
        .orElse(null);
  }

  // --- the scheduler ------------------------------------------------------------------------------

  /** Ask for a pass soon; passes coalesce. */
  public void kick() {
    if (!kicked.compareAndSet(false, true)) {
      return;
    }
    try {
      pass.submit(
          () -> {
            kicked.set(false);
            try {
              reconcile();
            } catch (RuntimeException e) {
              LOG.warnf(e, "agent scheduler pass failed");
            }
          });
    } catch (RejectedExecutionException shuttingDown) {
      kicked.set(false);
    }
  }

  /**
   * For tests: returns once no pass is pending or running (qits-1562). A kick runs its pass on the
   * scheduler's own thread, and a test that hand-writes rows after a kicking door would otherwise
   * race that pass. The scheduler is one thread, first in first out, so a no-op through it returns
   * once every pass submitted before it has finished; a pass that kicked again in the meantime is
   * waited out the same way. Takes neither lock, so a pass it waits on never waits on it. Public for
   * the contract states, which settle it between states (qits-1667): a pass one interaction kicked
   * must not place the next state's queued agent while that state is being recorded.
   */
  public void awaitSchedulerIdle() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    do {
      try {
        pass.submit(() -> {}).get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted waiting for the agent scheduler", e);
      } catch (ExecutionException | TimeoutException e) {
        throw new IllegalStateException("the agent scheduler did not settle", e);
      }
    } while (kicked.get());
  }

  /**
   * For tests: returns once every slot start a pass submitted ({@link #slotStarter}) has run
   * (qits-2265). One thread, first in first out, so a no-op through it waits out every start
   * submitted before it; a start may wait {@link TargetPlacement#ENDING_DEADLINE}, so this waits
   * longer.
   */
  void awaitSlotStartsIdle() {
    try {
      slotStarter
          .submit(() -> {})
          .get(TargetPlacement.ENDING_DEADLINE.plusSeconds(15).toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for the slot starts", e);
    } catch (ExecutionException | TimeoutException e) {
      throw new IllegalStateException("the slot starts did not settle", e);
    }
  }

  /**
   * Runs {@code work} while no scheduler pass runs, and so while no agent is started and no turn is
   * said on any slot (qits-2091): every start and every turn is {@link #drive}'s, under the pass
   * lock, and the doors only write rows. What must see a slot idle and act on it before a turn can
   * begin there — the stale-resolver refresh — runs its check and its act in here.
   */
  public <T> T betweenPasses(Supplier<T> work) {
    synchronized (passLock) {
      return work.get();
    }
  }

  /** One scheduler pass; see the class javadoc. Serialised: one pass at a time. */
  public void reconcile() {
    synchronized (passLock) {
      retryPushes();
      try {
        waits.sweep();
      } catch (RuntimeException e) {
        LOG.warnf(e, "declared-wait sweep failed");
      }
      try {
        waits.resolveUnresolved();
      } catch (RuntimeException e) {
        LOG.warnf(e, "declared-wait subject lookup failed");
      }
      resumeYielded();
      placeQueued();
      repairStaleIdle();
      yieldBlocked();
      nudgeIdle();
      driveRunning();
      obsoleteDropped();
      obsoleteReleasedClosed();
      cleanUp();
      releaseStoppedSlots();
      removeEmptyWorkspaces();
      try {
        // Last, so an agent this pass made OBSOLETE clears quietly, and what time alone brings
        // (an idle agent, a block with no @desk comment, an overdue wait) is announced.
        attentions.reevaluateAll();
      } catch (RuntimeException e) {
        LOG.warnf(e, "agent attention pass failed");
      }
    }
  }

  /**
   * Step 1: every yielded agent with something to hear is RUNNING again at once, before anyone new
   * is placed. Another RUNNING agent in its workspace does not hold it back: its harness never
   * stopped, so it hears the turn once it is not BUSY, or after the launch window regardless
   * ({@link #drive}).
   */
  void resumeYielded() {
    synchronized (placeLock) {
      Instant now = Instant.now();
      List<UUID> candidates =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      agents.findPlacedLive().stream()
                          .filter(a -> a.runState == AgentRunState.YIELDED && a.pendingText != null)
                          .map(a -> a.id)
                          .toList());
      if (candidates.isEmpty()) {
        return;
      }
      List<AgentResumed> resumed =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    List<AgentResumed> out = new ArrayList<>();
                    for (UUID candidate : candidates) {
                      // Locked and read again in a transaction of its own (qits-1970), as every
                      // other writer of the run state is: a stop committing between the read above
                      // and this write was undone. Its own transaction, so the row is read fresh
                      // under the lock rather than taken from the read's persistence context.
                      AgentWorktree a =
                          agents
                              .findByIdOptional(
                                  candidate, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                              .orElse(null);
                      if (a == null
                          || a.state == AgentState.REMOVED
                          || a.runState != AgentRunState.YIELDED
                          || a.pendingText == null) {
                        continue;
                      }
                      a.runState = AgentRunState.RUNNING;
                      placedIfNot(a, now);
                      LOG.infof("Agent %s resumes in workspace %s", a.id, a.workspaceId);
                      out.add(resumed(a, AgentResumed.TURN_PENDING, now));
                    }
                    return out;
                  });
      resumed.forEach(this::announce);
    }
  }

  /** Step 2: each QUEUED agent to a slot (D17). */
  void placeQueued() {
    synchronized (placeLock) {
      List<AgentWorktree> queued = QuarkusTransaction.requiringNew().call(() -> agents.findQueued());
      waitingForCapacity.retainAll(queued.stream().map(a -> a.id).toList());
      Instant now = Instant.now();
      for (AgentWorktree agent : queued) {
        Requeued held = requeued.get(agent.id);
        if (held != null && held.notBefore().isAfter(now)) {
          continue;
        }
        // Its own failed slot first (qits-3002): started over again in place, its volume and the
        // partial clone in it are the next provision's head start.
        Workspace own = QuarkusTransaction.requiringNew().call(() -> ownFailedSlot(agent));
        Long slot = null;
        if (own != null) {
          if (own.runtimeStatus == WorkspaceRuntimeStatus.FAILED) {
            restartInPlace(agent, own);
            continue;
          }
          Long ownId = own.id;
          if (QuarkusTransaction.requiringNew().call(() -> free(ownId, agent))) {
            // It left FAILED: what is asked of it from here is a new failure's.
            slotStarts.remove(ownId);
            slot = ownId;
          }
        }
        if (slot == null) {
          slot = QuarkusTransaction.requiringNew().call(() -> emptySlotFor(agent));
        }
        TargetCapacity capacity = null;
        if (slot == null) {
          capacity = agent.admin ? null : targetCapacity();
          if (capacity == null || capacity.free()) {
            try {
              slot = workspaces.createSlot(agent.repositoryId, agent.admin).id;
            } catch (RuntimeException refused) {
              LOG.warnf(
                  refused, "Could not create a workspace for agent %s; it stays queued", agent.id);
            }
          }
        }
        if (slot == null) {
          slot = QuarkusTransaction.requiringNew().call(() -> yieldedSlotFor(agent));
        }
        if (slot == null) {
          if (capacity != null && !capacity.free() && waitingForCapacity.add(agent.id)) {
            LOG.infof(
                "Agent %s stays queued for a workspace slot: %d workspace(s) of this service wait"
                    + " for one already",
                agent.id,
                capacity.waiting());
          }
          continue;
        }
        Long chosen = slot;
        boolean placed =
            QuarkusTransaction.requiringNew()
                .call(
                    () -> {
                      // Locked (qits-1667), as markRemoved is: read unlocked, a discard committing
                      // between this check and the write below left a REMOVED agent RUNNING.
                      AgentWorktree row =
                          agents
                              .findByIdOptional(
                                  agent.id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                              .orElse(null);
                      if (row == null
                          || row.state != AgentState.ACTIVE
                          || row.runState != AgentRunState.QUEUED) {
                        return false;
                      }
                      // Checked again where it is written: an agent of the slot may have woken
                      // since it was chosen. The next pass tries again.
                      if (!free(chosen, row)) {
                        return false;
                      }
                      row.workspaceId = chosen;
                      row.runState = AgentRunState.RUNNING;
                      // Placed now, and not started there yet (qits-2007).
                      row.placedAt = Instant.now();
                      row.startedAt = null;
                      agents.flush();
                      return true;
                    });
        if (!placed) {
          LOG.debugf("Workspace %s was taken before agent %s got it", chosen, agent.id);
          continue;
        }
        waitingForCapacity.remove(agent.id);
        LOG.infof("Agent %s placed in workspace %s", agent.id, chosen);
        announce(
            new AgentPlaced(
                agent.id.toString(), agent.workId, idOf(chosen), agent.repositoryId, Instant.now()));
        changePublisher.fire(agent.repositoryId, chosen, WorkspaceChangeHint.Topic.AGENTS);
      }
    }
  }

  /**
   * The TARGET slot a QUEUED agent starts over again in place (qits-3002), or null: the slot its
   * last provision failure was counted in ({@link ProvisionFailures#lastSlot}), while it is kept for
   * the agent ({@link #keptFor}). A slot that failed at its provision deadline, or on a transient
   * {@code git clone exited 128}, holds a partial clone in its {@code qits_workspace_<n>} volume,
   * and qits-system grants a new lease of the same row on the target that holds that volume (the
   * work volume pins), so a restart of the same row resumes the clone: the daemon skips the root
   * clone over an existing {@code .git} and fetches only the submodules that are missing. In a
   * transaction.
   */
  private Workspace ownFailedSlot(AgentWorktree agent) {
    if (agent.provisionFailures <= 0
        || agent.state != AgentState.ACTIVE
        || agent.runState != AgentRunState.QUEUED) {
      return null;
    }
    Long id = ProvisionFailures.lastSlot(agent.provisionFailureSlots);
    if (id == null) {
      return null;
    }
    Workspace slot = workspaceRepository.findActiveById(id).orElse(null);
    return slot != null && keptFor(agent, slot) ? slot : null;
  }

  /**
   * Whether {@code slot}, where {@code agent}'s last provision failure was counted, is kept for it
   * to start over again in place (qits-3002): an ACTIVE TARGET slot of its wrapper and posture,
   * below the bound — {@link #provisionFailureLimit}, at which the agent is STOPPED and its count
   * reset anyway, or {@link #REUSE_FAILURES_MAX} with the limit off — and, while it reads FAILED,
   * neither failed in a way that reads as a corrupt clone ({@link ProvisionFailures#discardsVolume})
   * nor asked to start {@link #REUSE_ASKS_MAX} times already. A slot not kept is retired like any
   * other empty one ({@link #removeEmptyWorkspaces}), its volume with it.
   */
  private boolean keptFor(AgentWorktree agent, Workspace slot) {
    if (slot.status != WorkspaceStatus.ACTIVE
        || slot.branch != null
        || slot.admin != agent.admin
        || slot.placement != WorkspacePlacement.TARGET
        || !Objects.equals(slot.repositoryId, agent.repositoryId)) {
      return false;
    }
    int bound = provisionFailureLimit > 0 ? provisionFailureLimit : REUSE_FAILURES_MAX;
    if (agent.provisionFailures >= bound) {
      return false;
    }
    if (slot.runtimeStatus != WorkspaceRuntimeStatus.FAILED) {
      return true;
    }
    if (ProvisionFailures.discardsVolume(slot.runtimeError)) {
      return false;
    }
    Requeued asked = slotStarts.get(slot.id);
    return asked == null || asked.times() < REUSE_ASKS_MAX;
  }

  /**
   * Asks {@code slot}, the FAILED slot {@code agent} failed in, to start again in place (qits-3002),
   * off the pass and under the per-slot backoff ({@link #slotStarts}) a turn's start uses. The agent
   * stays QUEUED until the slot no longer reads FAILED, so {@link #drive} never sees it placed in a
   * FAILED slot and counts the same failure twice; {@link #placeQueued} then places it there.
   */
  private void restartInPlace(AgentWorktree agent, Workspace slot) {
    Instant now = Instant.now();
    Requeued asked = slotStarts.get(slot.id);
    if (asked != null && asked.notBefore().isAfter(now)) {
      return;
    }
    Requeued next =
        asked == null ? new Requeued(1, now.plus(REQUEUE_BACKOFF)) : again(asked, now);
    slotStarts.put(slot.id, next);
    LOG.infof(
        "Agent %s starts its failed workspace %s again in place, keeping its volume and the partial"
            + " clone in it (failure %d in a row)%s",
        agent.id,
        slot.id,
        Integer.valueOf(agent.provisionFailures),
        next.times() > 1 ? ", ask " + next.times() + " in a row" : "");
    submitSlotStart(slot.id);
  }

  /**
   * An ACTIVE, not FAILED workspace of the agent's wrapper and posture that hosts no live agent — so none that
   * holds its wrapper branch either ({@link #holdsBranchOf}).
   */
  private Long emptySlotFor(AgentWorktree agent) {
    for (Workspace workspace : slotsOf(agent)) {
      if (agents.findLiveByWorkspace(workspace.id).isEmpty()) {
        return workspace.id;
      }
    }
    return null;
  }

  /** A workspace of the agent's wrapper and posture whose agents have all yielded, none waiting to resume. */
  private Long yieldedSlotFor(AgentWorktree agent) {
    for (Workspace workspace : slotsOf(agent)) {
      List<AgentWorktree> live = agents.findLiveByWorkspace(workspace.id);
      if (!live.isEmpty() && allYielded(live) && !holdsBranchOf(live, agent)) {
        return workspace.id;
      }
    }
    return null;
  }

  /**
   * Whether a queued agent may take the workspace: it hosts no live agent, or all have yielded, and
   * none of them holds the agent's wrapper branch.
   */
  private boolean free(Long workspaceId, AgentWorktree agent) {
    List<AgentWorktree> live = agents.findLiveByWorkspace(workspaceId);
    return allYielded(live) && !holdsBranchOf(live, agent);
  }

  private static boolean allYielded(List<AgentWorktree> live) {
    // A STOPPED agent holds no slot (epic qits-1667), whatever is pending on its row.
    return live.stream()
        .allMatch(
            a ->
                a.runState == AgentRunState.STOPPED
                    || (a.runState == AgentRunState.YIELDED && a.pendingText == null));
  }

  /**
   * Whether another live agent (ACTIVE or OBSOLETE: an OBSOLETE one keeps its worktree until it is
   * REMOVED) holds the agent's wrapper branch of the same repository there (qits-1217). Git checks a
   * branch out in one worktree of a clone at a time, so the daemon would refuse the start with
   * "already checked out", every pass.
   */
  private static boolean holdsBranchOf(List<AgentWorktree> live, AgentWorktree agent) {
    return live.stream()
        .anyMatch(
            a ->
                !a.id.equals(agent.id)
                    && a.state != AgentState.REMOVED
                    && Objects.equals(a.repositoryId, agent.repositoryId)
                    && Objects.equals(a.wrapperBranch, agent.wrapperBranch));
  }

  /**
   * The ACTIVE slot workspaces (no branch of their own) of an agent's wrapper and posture. A FAILED
   * one is none (qits-1233): nothing restarts it, so an agent placed there would never start; it
   * is retired once empty.
   */
  private List<Workspace> slotsOf(AgentWorktree agent) {
    return workspaceRepository.findActiveByRepositoryId(agent.repositoryId).stream()
        .filter(
            w ->
                w.branch == null
                    && w.admin == agent.admin
                    && w.runtimeStatus != WorkspaceRuntimeStatus.FAILED)
        .toList();
  }

  /**
   * Whether a new regular workspace may be asked for (epic qits-1481): while no TARGET row of this
   * service waits QUEUED for a slot ({@link WorkspaceRepository#countWaitingForTarget}). qits-system
   * decides which target has room; this service only keeps from piling leases up in its queue, as it
   * kept from creating rows no runner could take. An admin workspace needs none (DIRECT, on the
   * platform host).
   */
  TargetCapacity targetCapacity() {
    return QuarkusTransaction.requiringNew()
        .call(() -> new TargetCapacity(workspaceRepository.countWaitingForTarget()));
  }

  /** How many of this service's workspaces wait for a slot. */
  record TargetCapacity(long waiting) {
    boolean free() {
      return waiting == 0;
    }
  }

  /**
   * Step 3: a RUNNING agent waiting for input yields to an agent that wants its slot (D14, D16). A
   * yield writes the row and nothing else: the harness keeps running and the agent stays started,
   * so its terminal, turns and entity updates keep working (qits-1212).
   */
  void yieldBlocked() {
    synchronized (passLock) {
      Instant before = Instant.now().minus(yieldAfter);
      List<AgentWorktree> candidates =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    List<AgentWorktree> queued = agents.findQueued();
                    List<AgentWorktree> out = new ArrayList<>();
                    Map<Long, List<AgentWorktree>> byWorkspace = placedByWorkspace();
                    // An agent waiting for input on a declared wait yields at once: it said what it
                    // waits on, so there is nothing to debounce (qits-1153, W5).
                    java.util.Set<UUID> onAWait = new java.util.HashSet<>();
                    waitRows
                        .findOpenByAgents(
                            byWorkspace.values().stream().flatMap(List::stream).map(a -> a.id).toList())
                        .forEach(w -> onAWait.add(w.agentId));
                    for (List<AgentWorktree> live : byWorkspace.values()) {
                      for (AgentWorktree agent : live) {
                        if (agent.runState != AgentRunState.RUNNING
                            || agent.waitingSince == null
                            || !quietLongEnough(agent, before, onAWait.contains(agent.id))
                            || agent.pendingText != null) {
                          continue;
                        }
                        boolean resumeWaits =
                            live.stream()
                                .anyMatch(
                                    a -> a.runState == AgentRunState.YIELDED && a.pendingText != null);
                        boolean newWaits =
                            queued.stream()
                                .anyMatch(
                                    q ->
                                        q.repositoryId.equals(agent.repositoryId)
                                            && q.admin == agent.admin);
                        if (resumeWaits || newWaits) {
                          out.add(agent);
                        }
                      }
                    }
                    return out;
                  });
      for (AgentWorktree agent : candidates) {
        if (!writeYield(agent.id)) {
          continue;
        }
        LOG.infof("Agent %s yielded workspace %s", agent.id, agent.workspaceId);
        announce(
            new AgentYielded(
                agent.id.toString(),
                agent.workId,
                idOf(agent.workspaceId),
                agent.repositoryId,
                Instant.now()));
        resumeYielded();
        placeQueued();
      }
    }
  }

  /**
   * Whether a waiting agent has been quiet long enough to yield (qits-1511). The clock is the later
   * of {@code waitingSince} and {@code lastActivityAt}: a turn typed into a waiting agent leaves
   * {@code waitingSince} standing until the harness's BUSY frame clears it, and stamps {@code
   * lastActivityAt}, so in the seconds between the typing and that frame the agent is not yielded
   * from under its new turn. An agent on a declared wait yields at once (qits-1153, W5) — but only
   * while nothing came since it stopped; after a typed turn it is debounced like any other.
   */
  private static boolean quietLongEnough(AgentWorktree agent, Instant before, boolean onAWait) {
    boolean since =
        agent.lastActivityAt != null && agent.lastActivityAt.isAfter(agent.waitingSince);
    if (onAWait && !since) {
      return true;
    }
    Instant quietSince = since ? agent.lastActivityAt : agent.waitingSince;
    return !quietSince.isAfter(before);
  }

  /**
   * Step 2b, before the yield (qits-1511): an agent whose turn ended but whose row never heard it is
   * treated as waiting since its last frame. A qits-workspace-daemon from before qits-1511 could
   * swallow a turn's Stop, and a running workspace keeps the daemon it booted with: such an agent
   * reads IDLE or WAITING, has no {@code waitingSince}, and the yield and the nudge — which both
   * need one — never see it again.
   *
   * <p>Repaired when every one of {@link #staleIdle} holds and the daemon of its workspace reads it
   * IDLE or WAITING. BUSY is a turn in progress, and no reading at all (the daemon is not connected,
   * or the session ENDED) says nothing about it: both are left alone. The quiet time is past the
   * daemon's own background-work grace, so the daemon itself would call it idle. The write is
   * re-checked on the locked row, and relayed to qits-projects as a waiting flip ({@link
   * #CAUSE_STALE_IDLE}) at {@code lastActivityAt}, as {@link #onActivity} relays a Stop.
   */
  void repairStaleIdle() {
    repairStaleIdle(staleIdleAfter);
  }

  /** {@link #repairStaleIdle()} with the quiet time given, for a test to stand anywhere. */
  void repairStaleIdle(Duration after) {
    if (after == null || after.isZero() || after.isNegative() || !activity.isResolvable()) {
      return;
    }
    synchronized (passLock) {
      Instant now = Instant.now();
      AgentActivityView view = activity.get();
      List<UUID> candidates =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      agents.findPlacedLive().stream()
                          .filter(a -> staleIdle(a, now, after) && readsIdle(view, a.id))
                          .map(a -> a.id)
                          .toList());
      boolean repaired = false;
      for (UUID id : candidates) {
        AgentWorktree written =
            QuarkusTransaction.requiringNew()
                .call(
                    () -> {
                      AgentWorktree row =
                          agents
                              .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                              .orElse(null);
                      if (row == null || !staleIdle(row, now, after) || !readsIdle(view, id)) {
                        return null;
                      }
                      row.waitingSince = row.lastActivityAt;
                      return row;
                    });
        if (written == null) {
          continue;
        }
        LOG.infof(
            "Agent %s read %s with no frame for %s and no turn-ended report: treated as waiting"
                + " since %s",
            id,
            view.activityOf(id.toString()).orElse(null),
            after,
            written.lastActivityAt);
        waits.relayActivity(
            written.workId, id, true, CAUSE_STALE_IDLE, written.sessionId, written.lastActivityAt);
        repaired = true;
      }
      if (repaired) {
        kick();
      }
    }
  }

  /**
   * Every row condition of {@link #repairStaleIdle} (qits-1511): ACTIVE, placed (RUNNING or
   * YIELDED) with no start refused, no {@code waitingSince}, nothing pending, and no frame for
   * {@code after}.
   */
  private static boolean staleIdle(AgentWorktree agent, Instant now, Duration after) {
    return agent.state == AgentState.ACTIVE
        && (agent.runState == AgentRunState.RUNNING || agent.runState == AgentRunState.YIELDED)
        && agent.workspaceId != null
        && agent.startRefusal == null
        && agent.waitingSince == null
        && agent.pendingText == null
        && agent.lastActivityAt != null
        && !agent.lastActivityAt.plus(after).isAfter(now);
  }

  /** Whether the agent's daemon reads it IDLE or WAITING: not BUSY, not ENDED, not unknown. */
  private static boolean readsIdle(AgentActivityView view, UUID id) {
    AgentActivityState state = view.activityOf(id.toString()).orElse(null);
    return state == AgentActivityState.IDLE || state == AgentActivityState.WAITING;
  }

  /** The nudge (qits-1460): short, and naming the three ways out of a turn. */
  static String nudgeText(String workId) {
    return "You ended your turn with no open wait and no block on "
        + workId
        + ". Carry on with the phase; or, if you are waiting on something, declare it with"
        + " `qits wait …` and end your turn; or, if you cannot go on, call `work_block` with what"
        + " is in the way.";
  }

  /**
   * The nudge for an agent that blocked its own item and declared no wait (qits-1511): wait on
   * what the platform can see, or leave the block for a person.
   */
  static String selfBlockedNudgeText(String workId) {
    return "You blocked "
        + workId
        + " yourself and have no open wait. If what you wait on is a release request, a CI run or"
        + " a work item, declare it with `qits wait …` so the platform wakes you when it moves, and"
        + " end your turn; if only a person can move it, leave the block as it is and end your"
        + " turn.";
  }

  /**
   * Step 3b, after the yield and before the drive (qits-1460): nudge a dispatched agent that ended
   * its turn with nothing open. Nothing else wakes such an agent: a wait match or timeout, a
   * dispatch phase and a delivery are the only turns it gets, so one that stops without declaring a
   * wait or a block sat idle until a person noticed.
   *
   * <p>An agent is nudged when every one of {@link #nudgeable} holds and it has no OPEN wait. One
   * that blocked its own item ({@link #selfBlocked}) is nudged too, with {@link
   * #selfBlockedNudgeText} and reason {@link AgentNudged#SELF_BLOCKED} (qits-1511). An
   * item between phases (REFINED, READY_FOR_DEV, IMPLEMENTED) is not nudged: its agent's phase is
   * done, and the next turn is the platform's dispatch of the next phase, not a nudge. The
   * quiet clock is {@code max(waitingSince, lastActivityAt)}: {@code waitingSince} is the only
   * signal that its turn ended (hooks fire only at turn boundaries, so a long turn sends no frame
   * and {@code lastActivityAt} alone would nudge busy agents), and any later frame restarts it. The
   * nudge is the wake path: it is written to {@code pending_text} on the locked row, re-checked
   * there, with {@code nudged_at} and {@code nudge_count} stamped, announced as {@link AgentNudged},
   * and said by {@link #drive} — a YIELDED agent is resumed for it first.
   *
   * <p>Not again: every frame moves {@code lastActivityAt}, the nudge's own delivery included, so a
   * counter is the guard. At most {@link #nudgeLimit} nudges go out in a row, each waiting twice as
   * long as the one before (qits-1511): the k-th needs {@code after × 2^(k-1)} of quiet, on the
   * same clock — 20, 40 and 80 minutes by default ({@link #quietNeeded}). {@code nudge_count}
   * goes back to 0 only where another turn is written (dispatch instruction, delivery, a wait's
   * wake) or a wait is declared — never in {@link #drive}, so the nudge's own delivery does not
   * count. An agent that answers a nudge with nothing stays idle, its item showing it waits for
   * a person.
   */
  void nudgeIdle() {
    nudgeIdle(nudgeAfter, nudgeLimit);
  }

  /** {@link #nudgeIdle()} with the quiet time and the limit given, for a test to stand anywhere. */
  void nudgeIdle(Duration after, int limit) {
    if (after == null || after.isZero() || after.isNegative() || limit <= 0) {
      return;
    }
    synchronized (passLock) {
      Instant now = Instant.now();
      List<UUID> candidates =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    List<AgentWorktree> quiet =
                        agents.findPlacedLive().stream()
                            .filter(a -> nudgeable(a, now, after, limit))
                            .toList();
                    if (quiet.isEmpty()) {
                      return List.<UUID>of();
                    }
                    Set<UUID> onAWait = new java.util.HashSet<>();
                    waitRows
                        .findOpenByAgents(quiet.stream().map(a -> a.id).toList())
                        .forEach(w -> onAWait.add(w.agentId));
                    return quiet.stream().map(a -> a.id).filter(id -> !onAWait.contains(id)).toList();
                  });
      boolean nudged = false;
      for (UUID id : candidates) {
        AgentNudged event =
            QuarkusTransaction.requiringNew()
                .call(
                    () -> {
                      AgentWorktree row =
                          agents
                              .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                              .orElse(null);
                      if (row == null
                          || !nudgeable(row, now, after, limit)
                          || !waitRows.findOpenByAgents(List.of(id)).isEmpty()) {
                        return null;
                      }
                      boolean self = selfBlocked(row);
                      row.pendingText =
                          self ? selfBlockedNudgeText(row.workId) : nudgeText(row.workId);
                      row.nudgedAt = now;
                      row.nudgeCount = row.nudgeCount + 1;
                      return new AgentNudged(
                          row.id.toString(),
                          row.workId,
                          idOf(row.workspaceId),
                          row.repositoryId,
                          row.nudgeCount,
                          self ? AgentNudged.SELF_BLOCKED : AgentNudged.IDLE,
                          now);
                    });
        if (event == null) {
          continue;
        }
        LOG.infof(
            "Agent %s of work item %s ended its turn with nothing open and was quiet for %s:"
                + " nudged (%d of %d)",
            id, event.workId(), quietNeeded(after, event.nudgeCount() - 1), event.nudgeCount(), limit);
        announce(event);
        nudged = true;
      }
      if (nudged) {
        kick();
      }
    }
  }

  /**
   * Every condition of a nudge but the open waits, read off the row (qits-1460): ACTIVE, placed
   * (RUNNING or YIELDED) with no start refused, dispatched on a work item that is neither closed nor
   * between phases ({@link #BETWEEN_PHASES}), with
   * nothing pending, not explicitly blocked by anybody but itself ({@link #selfBlocked}), waiting
   * for input, under {@code limit}, and quiet for
   * {@link #quietNeeded} — {@code after} doubled for every nudge it has had in a row.
   */
  private static boolean nudgeable(AgentWorktree agent, Instant now, Duration after, int limit) {
    if (agent.state != AgentState.ACTIVE
        || (agent.runState != AgentRunState.RUNNING && agent.runState != AgentRunState.YIELDED)
        || agent.startRefusal != null
        || agent.workId == null
        || isClosed(agent.entityStatus)
        || isBetweenPhases(agent.entityStatus)
        || agent.pendingText != null
        || (explicitlyBlocked(agent) && !selfBlocked(agent))
        || agent.waitingSince == null
        || agent.nudgeCount >= limit) {
      return false;
    }
    Instant quietSince =
        agent.lastActivityAt != null && agent.lastActivityAt.isAfter(agent.waitingSince)
            ? agent.lastActivityAt
            : agent.waitingSince;
    return !quietSince.plus(quietNeeded(after, agent.nudgeCount)).isAfter(now);
  }

  /**
   * The quiet time the next nudge needs when {@code nudgesInARow} went out already (qits-1511):
   * {@code after × 2^nudgesInARow}, so the k-th nudge in a row waits twice as long as the one
   * before. The exponent is capped, far beyond any sensible limit, so the product cannot overflow.
   */
  static Duration quietNeeded(Duration after, int nudgesInARow) {
    return after.multipliedBy(1L << Math.min(Math.max(nudgesInARow, 0), 20));
  }

  /**
   * Whether the agent's item carries a block somebody set (qits-1460): {@code EXPLICIT} or {@code
   * BOTH}. The derived {@code AGENT_WAITING} block alone is the "waiting for you" of a stalled agent
   * — exactly what a nudge is for — so it does not count. A block with no source (a dispatch's facts
   * name none) is read as explicit: not nudging is the safe side.
   */
  /**
   * Whether the agent blocked its own item (qits-1511): {@code EXPLICIT} or {@code BOTH} — not a
   * missing source — set by its own commissioned token's subject, as qits-projects names it in
   * {@code blockedBy}. {@code BOTH} is the normal state of exactly the agent this nudge is for: the
   * derived {@code AGENT_WAITING} block joins an idle self-blocked agent's explicit one once
   * qits-projects' AgentWaiting sweep re-announces the item, within its debounce — so an agent that
   * blocks its own item and then sits idle with no open wait reads {@code BOTH}, not {@code
   * EXPLICIT}, by the time this is asked. Such an agent is nudged like an unblocked one, with
   * {@link #selfBlockedNudgeText}: it may be waiting on something the platform can wake it for, and
   * never said so. The explicit block's author is what decides — a block a person set, or with no
   * author, still exempts the agent whether the source is {@code EXPLICIT} or {@code BOTH}.
   */
  static boolean selfBlocked(AgentWorktree agent) {
    return Boolean.TRUE.equals(agent.entityBlocked)
        && ("EXPLICIT".equals(agent.blockSource) || "BOTH".equals(agent.blockSource))
        && agent.commissionedTokenSubject != null
        && agent.commissionedTokenSubject.equals(agent.blockAuthor);
  }

  private static boolean explicitlyBlocked(AgentWorktree agent) {
    if (!Boolean.TRUE.equals(agent.entityBlocked)) {
      return false;
    }
    return agent.blockSource == null
        || "EXPLICIT".equals(agent.blockSource)
        || "BOTH".equals(agent.blockSource);
  }

  /**
   * Write the yield of one candidate: RUNNING becomes YIELDED. Only a write is a yield (qits-1212):
   * an agent that is no longer RUNNING when its row is read again (it works again, or a wait or a
   * turn woke it and it ran) yielded nothing, so the caller logs nothing and places nobody on its
   * account.
   *
   * @return whether the row was written
   */
  boolean writeYield(UUID id) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              AgentWorktree row = agents.findById(id);
              if (row == null || row.runState != AgentRunState.RUNNING) {
                return false;
              }
              // waitingSince stays: a yielded agent still waits for a person, and the hook of the
              // turn it resumes on is the flip that clears it.
              row.runState = AgentRunState.YIELDED;
              return true;
            });
  }

  /**
   * Step 4: start the RUNNING agents and tell them what they have still to hear; start the placed
   * YIELDED agents this process has not started on their daemon's current connection (qits-1212).
   *
   * <p>A yielded agent keeps its harness, so it has to be started like any other placed agent after
   * its daemon connects again or this service restarts: the daemon keeps the agent credential in
   * memory only, and {@link #started} begins empty. Without that its harness is gone after a daemon
   * restart, and {@link #mark} relays nothing to it until it is woken. It is only started ({@link
   * #ensureStarted}): its run state stays YIELDED and its pending turn stays on the row, for
   * {@link #resumeYielded} to make it RUNNING and {@link #drive} to say it. A start of an agent
   * whose harness still runs launches nothing in the daemon, so no agent gets a second harness; a
   * RUNNING agent's pending turn then stays on the row and is said as a turn on the next pass
   * (qits-1225).
   */
  void driveRunning() {
    synchronized (passLock) {
      List<AgentWorktree> placed =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      agents.findPlacedLive().stream()
                          .filter(
                              a ->
                                  a.runState == AgentRunState.RUNNING
                                      || (a.runState == AgentRunState.YIELDED
                                          && !started.containsKey(a.id)))
                          .toList());
      for (AgentWorktree agent : placed) {
        try {
          if (agent.runState == AgentRunState.RUNNING) {
            drive(agent);
          } else {
            ensureStarted(agent);
          }
        } catch (RuntimeException e) {
          LOG.warnf(e, "Could not drive agent %s", agent.id);
        }
      }
    }
  }

  /**
   * A placed YIELDED agent's harness, started on its daemon's current connection with no
   * instruction (qits-1212). Nothing else: no turn, the pending text untouched, the run state left
   * YIELDED, and a workspace that is gone is left to the resume, which makes it RUNNING and lets
   * {@link #drive} queue it for a new one.
   */
  private void ensureStarted(AgentWorktree agent) {
    Workspace workspace =
        QuarkusTransaction.requiringNew()
            .call(() -> workspaceRepository.findByIdOptional(agent.workspaceId).orElse(null));
    if (workspace == null || workspace.status != WorkspaceStatus.ACTIVE) {
      return;
    }
    if (!daemonLive(workspace.id)) {
      // A turn it has still to hear wants the slot up, stopped or failed (qits-2265); with none, a
      // yielded agent leaves its slot as it is.
      if (require(agent.id).pendingText != null) {
        startSlotForTurn(agent, workspace);
      }
      return;
    }
    if (!daemon.isResolvable()) {
      return;
    }
    start(agent, workspace, daemon.get(), false);
  }

  private void drive(AgentWorktree agent) {
    Workspace workspace =
        QuarkusTransaction.requiringNew()
            .call(() -> workspaceRepository.findByIdOptional(agent.workspaceId).orElse(null));
    if (workspace == null || workspace.status != WorkspaceStatus.ACTIVE) {
      // The slot is gone, and its worktree with it: the agent waits for a new one.
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                AgentWorktree row = agents.findById(agent.id);
                row.workspaceId = null;
                row.runState = AgentRunState.QUEUED;
                unplaced(row);
                row.queuedAt = Instant.now();
              });
      started.remove(agent.id);
      announce(
          new AgentRequeued(
              agent.id.toString(),
              agent.workId,
              idOf(agent.workspaceId),
              agent.repositoryId,
              AgentRequeued.WORKSPACE_GONE,
              "Workspace "
                  + agent.workspaceId
                  + " is gone; the agent is queued for another workspace.",
              Instant.now()));
      return;
    }
    if (workspace.runtimeStatus == WorkspaceRuntimeStatus.FAILED) {
      if (!AgentWorktreeGuard.mayHoldWorktree(agent, workspace.id)) {
        // Live daemon or not (qits-1750): a FAILED slot's daemon can stay registered and never
        // answer, so its start comes back UNREACHABLE every pass and nothing else moves the agent.
        requeueFromFailed(agent, workspace);
        return;
      }
      if (!daemonLive(workspace.id)) {
        // Its worktree is in that volume: moving the agent would let the empty slot be discarded
        // with it. It waits for the workspace — and, with a turn to hear, the pass starts it again
        // under the slot's backoff (qits-2265), where it used to wait for a person.
        recordRefusal(
            workspace.id,
            agent,
            "Workspace "
                + workspace.id
                + " failed to start again; the agent's worktree is there, so it waits for that"
                + " workspace, which is started again while the agent has a turn to hear.");
        startSlotForTurn(agent, workspace);
        return;
      }
    }
    if (!daemonLive(workspace.id)) {
      // A RUNNING agent has a turn to hear or a start to make, and neither happens in a slot no
      // daemon serves: a STOPPED one is started for it (qits-2265), where every pass used to
      // return here and its wake was never said.
      startSlotForTurn(agent, workspace);
      return;
    }
    if (!daemon.isResolvable()) {
      return;
    }
    AgentDaemon port = daemon.get();
    if (!started.containsKey(agent.id)) {
      start(agent, workspace, port, true);
      return;
    }
    AgentWorktree fresh = require(agent.id);
    if (fresh.pendingText == null) {
      pendingSince.remove(agent.id);
      return;
    }
    Instant waitingSince = pendingSince.computeIfAbsent(agent.id, id -> Instant.now());
    boolean busy =
        activity.isResolvable()
            && activity.get().activityOf(agent.id.toString()).orElse(null) == AgentActivityState.BUSY;
    if (busy && waitingSince.plusMillis(turnWindowMs).isAfter(Instant.now())) {
      return;
    }
    String text = fresh.pendingText;
    if (fresh.pendingCompact) {
      port.turn(workspace.id, agent.id.toString(), "/compact");
    }
    AgentDaemon.Outcome outcome = port.turn(workspace.id, agent.id.toString(), text);
    if (outcome == AgentDaemon.Outcome.UNKNOWN_AGENT) {
      // A daemon restart the socket did not show: start it again, with the text as its turn.
      started.remove(agent.id);
      return;
    }
    if (outcome != AgentDaemon.Outcome.OK) {
      return;
    }
    pendingSince.remove(agent.id);
    Instant now = Instant.now();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // Locked (qits-1603): an append that commits between this read and its write would
              // otherwise be cleared with the text it was appended to.
              AgentWorktree row =
                  agents
                      .findByIdOptional(agent.id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                      .orElseThrow();
              if (Objects.equals(row.pendingText, text)) {
                row.pendingText = null;
              }
              row.pendingCompact = false;
              // Typed is not taken (qits-1511): waitingSince stays until the harness says it works.
              // Its UserPromptSubmit is a BUSY frame, and onActivity clears waitingSince on that
              // flip and relays it to qits-projects — so the item's "waiting for you" clears when
              // the agent starts working, not when text was typed. A turn the harness swallows (a
              // permission dialog took it) sends no such frame: the agent still reads as waiting,
              // and the nudge and the yield still see it. lastActivityAt restarts both their quiet
              // clocks, so neither acts in the seconds before that frame arrives.
              row.lastActivityAt = now;
            });
  }

  /**
   * The agent's workspace never came up: FAILED, and the agent never started there ({@link
   * AgentWorktreeGuard#mayHoldWorktree}), so nothing of it is in its volume (qits-1233). Whether a
   * daemon is live does not matter (qits-1750): one can connect and then never answer, its API
   * bound only after a provisioning that hung.
   * Nothing will ever start the agent there — the scheduler does not restart a FAILED workspace,
   * and nobody else is told — so it is queued for another one, as for a workspace that is gone, and
   * the reason is stored as its start refusal for its view to show. The empty FAILED slot is then
   * retired by {@link #removeEmptyWorkspaces}, and {@link #slotsOf} never offers it again. A second
   * failure in a row waits before the agent is placed again ({@link #requeued}).
   *
   * <p>Counted on the row (qits-3007): failures in a row with the same cause ({@link
   * ProvisionFailures#cause}). The {@link #provisionFailureLimit}-th is not requeued: the agent is
   * STOPPED and its item blocked ({@link #stopForProvisionFailures}), where it used to be queued for
   * slot after slot, forever, while its item read PROVISIONING.
   *
   * <p>A TARGET slot is not always retired (qits-3002): below that limit, and unless its error reads
   * as a corrupt clone, the slot is kept for the agent ({@link #keptFor}) and {@link #placeQueued}
   * starts it again in place, so the next provision resumes the partial clone in its volume. The
   * count above is the same either way: one per failure, across the in-place restarts.
   */
  private void requeueFromFailed(AgentWorktree agent, Workspace workspace) {
    String why =
        workspace.runtimeError == null || workspace.runtimeError.isBlank()
            ? "it failed to start"
            : workspace.runtimeError;
    String cause = ProvisionFailures.cause(workspace.runtimeError);
    // [0] the count, [1] the slots tried, or null when the row moved on: the write below is the
    // only one that decides between QUEUED and STOPPED (qits-3007).
    Object[] taken =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  AgentWorktree row =
                      agents
                          .findByIdOptional(
                              agent.id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                          .orElse(null);
                  if (row == null || !Objects.equals(row.workspaceId, workspace.id)) {
                    return null;
                  }
                  int times =
                      ProvisionFailures.next(
                          row.provisionFailures, row.provisionFailureCause, cause);
                  String slots =
                      ProvisionFailures.slots(row.provisionFailureSlots, times > 1, workspace.id);
                  row.workspaceId = null;
                  unplaced(row);
                  if (provisionFailureLimit > 0 && times >= provisionFailureLimit) {
                    row.runState = AgentRunState.STOPPED;
                    // A restart, a person's prompt or a dispatch of the item starts it afresh.
                    row.provisionFailures = 0;
                    row.provisionFailureCause = null;
                    row.provisionFailureSlots = null;
                  } else {
                    row.runState = AgentRunState.QUEUED;
                    row.queuedAt = Instant.now();
                    row.provisionFailures = times;
                    row.provisionFailureCause = cause;
                    row.provisionFailureSlots = slots;
                  }
                  // Kept for its next start (qits-3002), read on the row as it now stands.
                  boolean inPlace =
                      row.runState == AgentRunState.QUEUED && keptFor(row, workspace);
                  return new Object[] {times, slots, inPlace};
                });
    started.remove(agent.id);
    if (taken == null) {
      return;
    }
    int times = (Integer) taken[0];
    String slots = (String) taken[1];
    boolean inPlace = (Boolean) taken[2];
    Instant now = Instant.now();
    noteProvisionFailure(agent.repositoryId, cause, now);
    if (provisionFailureLimit > 0 && times >= provisionFailureLimit) {
      stopForProvisionFailures(agent, workspace, why, times, slots, now);
      return;
    }
    Requeued again =
        requeued.merge(agent.id, new Requeued(1, now), (before, first) -> again(before, now));
    String detail =
        "Workspace "
            + workspace.id
            + " did not come up ("
            + why
            + (inPlace
                ? "); the agent is queued to start it again in place, keeping its partial clone"
                : "); the agent is queued for another workspace")
            + (again.times() > 1
                ? ", not before " + again.notBefore() + " (failure " + again.times() + " in a row)"
                : "")
            + ".";
    announce(
        new AgentRequeued(
            agent.id.toString(),
            agent.workId,
            idOf(workspace.id),
            agent.repositoryId,
            AgentRequeued.WORKSPACE_FAILED,
            detail,
            now));
    recordRefusal(workspace.id, agent, detail);
  }

  /**
   * The agent's {@code times}-th workspace in a row failed the same way (qits-3007): it is STOPPED,
   * not queued, so no further slot is made for it, and nothing but a restart, a person's prompt or
   * a dispatch of its item starts it again. The stop is announced as {@link AgentStopped} by {@link
   * #PROVISION_FAILURES_BY}, its start refusal names the cause and the slots tried, and its work
   * item is blocked with the same sentence ({@link WorkItemBlocker}), which lands on the item's
   * thread. A block that fails is logged and left: the agent stays stopped all the same.
   */
  private void stopForProvisionFailures(
      AgentWorktree agent, Workspace workspace, String why, int times, String slots, Instant now) {
    requeued.remove(agent.id);
    pendingSince.remove(agent.id);
    String reason =
        "Its workspace did not come up "
            + times
            + " times in a row with the same cause ("
            + why
            + "); slots tried: "
            + ProvisionFailures.describeSlots(slots)
            + ". The agent is stopped rather than queued for another workspace: fix the cause, then"
            + " restart the agent or dispatch the item again.";
    LOG.warnf(
        "Agent %s of work item %s is STOPPED after %d provision failures in a row: %s",
        agent.id, agent.workId, Integer.valueOf(times), reason);
    audit(agent, "stopped", PROVISION_FAILURES_BY, agent.runState, AgentRunState.STOPPED);
    announce(
        new AgentStopped(
            agent.id.toString(),
            agent.workId,
            idOf(workspace.id),
            agent.repositoryId,
            PROVISION_FAILURES_BY,
            agent.runState.name(),
            now));
    recordRefusal(workspace.id, agent, reason);
    if (workBlocker.isResolvable()) {
      try {
        WorkItemBlocker.Outcome outcome = workBlocker.get().block(agent.workId, reason);
        LOG.infof("Work item %s of agent %s: %s", agent.workId, agent.id, outcome);
      } catch (RuntimeException e) {
        LOG.warnf(
            e,
            "Agent %s is STOPPED after %d provision failures, but its work item %s could not be"
                + " blocked",
            agent.id,
            Integer.valueOf(times),
            agent.workId);
      }
    }
    settled(require(agent.id));
  }

  /**
   * One provision failure of {@code cause} for {@code repositoryId}, toward the requeue loop's own
   * signal (qits-3007): the {@link #provisionFailureAlarmCount}-th within {@link
   * #provisionFailureAlarmWindow} logs one ERROR, which becomes an error issue in qits-observability;
   * it is not logged again for that repository and cause until the window has passed. Answers
   * whether this one logged it.
   */
  boolean noteProvisionFailure(String repositoryId, String cause, Instant now) {
    if (provisionFailureAlarmCount <= 0) {
      return false;
    }
    String key = repositoryId + " | " + cause;
    Instant since = now.minus(provisionFailureAlarmWindow);
    int count;
    java.util.Deque<Instant> seen =
        provisionFailuresByCause.computeIfAbsent(key, k -> new java.util.ArrayDeque<>());
    synchronized (seen) {
      seen.addLast(now);
      while (!seen.isEmpty() && seen.peekFirst().isBefore(since)) {
        seen.pollFirst();
      }
      count = seen.size();
    }
    if (count < provisionFailureAlarmCount) {
      return false;
    }
    Instant last = provisionAlarmedAt.get(key);
    if (last != null && last.isAfter(since)) {
      return false;
    }
    provisionAlarmedAt.put(key, now);
    LOG.errorf(
        "Workspaces of repository %s failed to provision %d times within %s, each time: %s",
        repositoryId, Integer.valueOf(count), provisionFailureAlarmWindow, cause);
    return true;
  }

  /**
   * One more in a row after {@code before}: the first repeat waits {@link #REQUEUE_BACKOFF}, each
   * further one twice the last, up to {@link #REQUEUE_BACKOFF_MAX}.
   */
  private static Requeued again(Requeued before, Instant now) {
    int times = before.times() + 1;
    Duration wait = REQUEUE_BACKOFF.multipliedBy(1L << Math.min(times - 2, 10));
    return new Requeued(
        times, now.plus(wait.compareTo(REQUEUE_BACKOFF_MAX) > 0 ? REQUEUE_BACKOFF_MAX : wait));
  }

  /**
   * Start the agent on {@code workspace}'s daemon and record it in {@link #started}. With {@code
   * withTurn}, a RUNNING agent's pending text is its instruction and is taken off the row once the
   * daemon launched a harness with it. A start that launched nothing (the harness still ran: a
   * restart of this service, a reconnect of the daemon) attached to it and ignored the instruction:
   * the pending text and activity time stay, and the next {@link #drive}, the agent now started,
   * says the text as a turn (qits-1225). Without {@code withTurn} (a YIELDED agent, qits-1212), the
   * start carries no instruction and leaves the row's pending text and activity time alone: the
   * agent is only made to hold a harness again, and its turn is said once it is RUNNING.
   *
   * <p>A stop wins over a start (qits-1970). A row already STOPPED or REMOVED is not started, and
   * one that became so while the daemon launched — the call blocks for minutes — is neither
   * recorded nor announced as started: the harness just launched is stopped again with the
   * daemon's yield, because {@link #stop} asked the daemon before there was anything to stop.
   */
  private void start(AgentWorktree agent, Workspace workspace, AgentDaemon port, boolean withTurn) {
    AgentWorktree fresh = require(agent.id);
    if (halted(fresh)) {
      return;
    }
    if (!agent.holdsToken()) {
      mintToken(agent.id);
      fresh = require(agent.id);
    }
    String instruction = withTurn ? fresh.pendingText : null;
    AgentDaemon.Started answer =
        port.start(
            workspace.id,
            new AgentDaemon.Start(
                fresh.id.toString(),
                fresh.workId,
                fresh.entityId,
                fresh.wrapperBranch,
                fresh.harness.name(),
                fresh.sessionId,
                agentEnv(fresh),
                instruction,
                new EntityFacts(
                    fresh.entityTitle, fresh.entityStatus, Boolean.TRUE.equals(fresh.entityBlocked)),
                fresh.blockSource,
                agentConfig()));
    if (answer.outcome() != AgentDaemon.Outcome.OK) {
      if (answer.outcome() == AgentDaemon.Outcome.REFUSED) {
        recordRefusal(workspace.id, agent, answer.detail());
      }
      return;
    }
    lastRefusal.remove(agent.id);
    requeued.remove(agent.id);
    slotStarts.remove(workspace.id);
    boolean told = withTurn && answer.launched();
    AgentWorktree live =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // Locked, as drive's clear is (qits-1603): the compare against the instruction
                  // below, and the stop that may have landed while the daemon launched (qits-1970).
                  AgentWorktree row =
                      agents
                          .findByIdOptional(
                              agent.id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                          .orElseThrow();
                  if (halted(row)) {
                    return null;
                  }
                  // Under the row's lock, so a stop that follows removes it after this put.
                  started.put(agent.id, workspace.id);
                  // Its workspace came up (qits-3007): no failure in a row is left to count.
                  row.provisionFailures = 0;
                  row.provisionFailureCause = null;
                  row.provisionFailureSlots = null;
                  row.commandId = answer.commandId() == null ? row.commandId : answer.commandId();
                  row.sessionId = answer.sessionId() == null ? row.sessionId : answer.sessionId();
                  row.startedWorkspaceId = workspace.id;
                  // READY since this start (qits-2007); an attach to a harness that still ran (a
                  // reconnect, a restart of this service) keeps the time it was started.
                  if (row.startedAt == null || answer.launched()) {
                    row.startedAt = Instant.now();
                  }
                  row.startRefusal = null;
                  row.startRefusedAt = null;
                  if (told) {
                    row.lastActivityAt = Instant.now();
                    if (Objects.equals(row.pendingText, instruction)) {
                      row.pendingText = null;
                    }
                  }
                  return row;
                });
    if (live == null) {
      LOG.infof(
          "Agent %s was stopped while workspace %s launched it; its harness is stopped again",
          agent.id,
          workspace.id);
      // The daemon that just launched it, on the workspace it launched in: the daemon's yield.
      if (port.yield(workspace.id, agent.id.toString()) == AgentDaemon.Outcome.UNREACHABLE) {
        LOG.warnf(
            "Agent %s is stopped, but workspace %s's daemon did not stop the harness it just"
                + " launched: no daemon answered",
            agent.id,
            workspace.id);
      }
      return;
    }
    LOG.infof(
        "Agent %s %s in workspace %s%s",
        agent.id,
        !answer.launched() ? "attached" : answer.resumed() ? "resumed" : "started",
        workspace.id,
        !withTurn
            ? ", still yielded"
            : told || instruction == null ? "" : ", its turn still pending");
    announce(
        new AgentStarted(
            fresh.id.toString(),
            fresh.workId,
            idOf(workspace.id),
            fresh.repositoryId,
            answer.commandId() == null ? fresh.commandId : answer.commandId(),
            answer.launched(),
            answer.resumed(),
            Instant.now()));
    changePublisher.fire(agent.repositoryId, workspace.id, WorkspaceChangeHint.Topic.AGENTS);
  }

  /**
   * The {@code qits-agent-config} checkout a start asks the daemon to make (qits-1382): null unless
   * BOTH properties are set, so a half-configured pair is the same as the feature being off rather
   * than a daemon call with one blank field.
   */
  private AgentDaemon.AgentConfig agentConfig() {
    String repositoryId = agentConfigRepositoryId.filter(v -> !v.isBlank()).orElse(null);
    String repositoryPath = agentConfigRepositoryPath.filter(v -> !v.isBlank()).orElse(null);
    return repositoryId == null || repositoryPath == null
        ? null
        : new AgentDaemon.AgentConfig(repositoryId, repositoryPath);
  }

  /**
   * A refused start (qits-1217): logged and stored on the row once per distinct detail, so the
   * agent's view says why it does not run while the scheduler keeps trying every pass. The next
   * accepted start clears it. A workspace that never came up is stored the same way (qits-1233).
   */
  private void recordRefusal(Long workspaceId, AgentWorktree agent, String detail) {
    String said =
        detail == null || detail.isBlank()
            ? "The workspace daemon refused to start the agent and gave no reason."
            : detail;
    if (Objects.equals(lastRefusal.put(agent.id, said), said)) {
      return;
    }
    LOG.warnf("Workspace %s refused to start agent %s: %s", workspaceId, agent.id, said);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(agent.id);
              if (row == null || Objects.equals(row.startRefusal, said)) {
                return;
              }
              row.startRefusal = said;
              row.startRefusedAt = Instant.now();
            });
    announce(
        new AgentStartRefused(
            agent.id.toString(),
            agent.workId,
            idOf(workspaceId),
            agent.repositoryId,
            said,
            Instant.now()));
    changePublisher.fire(agent.repositoryId, workspaceId, WorkspaceChangeHint.Topic.AGENTS);
  }

  /**
   * Step 5a (qits-1276): every ACTIVE agent whose item is DROPPED is OBSOLETE, released or not — a
   * dropped item's branch is never released, and only a release used to obsolete an agent, so a
   * dropped item's agent held its slot for good. Read from the row's own {@code entityStatus}, so a
   * row that was already DROPPED before this step existed heals on the next pass. Without a release
   * only DROPPED: a VERIFIED or DONE item's agent still has its own work to release, and is made
   * OBSOLETE once a release consumed its branch ({@link #obsoleteReleasedClosed}, qits-1605). A
   * dispatch that revives the agent clears the stale word in the same transaction as the revive
   * ({@link #activeOrRevived}), so this step does not obsolete it again.
   */
  void obsoleteDropped() {
    synchronized (passLock) {
      List<AgentObsolete> obsolete =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    Instant now = Instant.now();
                    List<AgentObsolete> out = new ArrayList<>();
                    for (AgentWorktree agent : agents.findActiveByEntityStatus(DROPPED)) {
                      agent.state = AgentState.OBSOLETE;
                      agent.obsoleteAt = now;
                      // Nothing was released: no version, no commit.
                      out.add(
                          new AgentObsolete(
                              agent.id.toString(),
                              agent.workId,
                              idOf(agent.workspaceId),
                              agent.repositoryId,
                              agent.wrapperBranch,
                              null,
                              null,
                              now));
                    }
                    return out;
                  });
      for (AgentObsolete event : obsolete) {
        LOG.infof("Work item %s is dropped: agent %s is obsolete", event.workId(), event.agentId());
        announce(event);
      }
    }
  }

  /**
   * Step 5b (qits-1605): an ACTIVE agent whose item is VERIFIED or DONE is OBSOLETE once its wrapper
   * branch's work has been released — the coordinator's rule, "an agent ends when its item is
   * VERIFIED or later and its last release has finalized, and not before". Released means one of:
   *
   * <ul>
   *   <li>a release consumed the branch ({@code branchConsumedAt}): it came first, while the item
   *       was open ({@link #resolveReleasedBranch}), and the close completes the pair. {@link
   *       AgentObsolete} carries that release's stored version and commit;
   *   <li>no release consumed it since the agent was last dispatched, but the branch holds nothing
   *       the repository's default branch lacks: gone from the git host, or its tip already on the
   *       default branch ({@link WorkspaceService#branchHoldsNothingBeyond}). qits-1596's agent sat
   *       ACTIVE 2.5 h so: the item was VERIFIED, qits-projects re-created its wrapper branch at
   *       main for a release request that had already folded, and no release ever called the
   *       resolution door for it. {@link AgentObsolete} carries no version and no commit.
   * </ul>
   *
   * A VERIFIED item whose branch is still ahead of the default branch stays ACTIVE: its pending
   * release consumes the branch, and the door ends the agent then. The git question is asked
   * outside any transaction, at most once per agent per {@code
   * qits.workspace.agent.closed-branch-check-every}, and fails closed: an error, an unresolvable
   * repository or an unanswered git host leaves the agent ACTIVE for the pass. The mark re-reads
   * the row and re-checks it. DROPPED is {@link #obsoleteDropped}'s, which needs no release. A
   * dispatch on the same wrapper branch clears the consumed marker ({@link #found}), so an agent
   * with work newer than the release waits for that work to be released too.
   */
  void obsoleteReleasedClosed() {
    obsoleteReleasedClosed(closedBranchCheckEvery);
  }

  /** {@link #obsoleteReleasedClosed()}, asking git at most once per {@code checkEvery}; zero: always. */
  void obsoleteReleasedClosed(Duration checkEvery) {
    synchronized (passLock) {
      List<AgentObsolete> obsolete =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    Instant now = Instant.now();
                    List<AgentObsolete> out = new ArrayList<>();
                    for (AgentWorktree agent :
                        agents.findActiveConsumedByEntityStatuses(RELEASED_CLOSING_STATUSES)) {
                      agent.state = AgentState.OBSOLETE;
                      agent.obsoleteAt = now;
                      out.add(
                          new AgentObsolete(
                              agent.id.toString(),
                              agent.workId,
                              idOf(agent.workspaceId),
                              agent.repositoryId,
                              agent.wrapperBranch,
                              agent.consumedVersion,
                              agent.consumedCommit,
                              now));
                    }
                    return out;
                  });
      for (AgentObsolete event : obsolete) {
        LOG.infof(
            "Work item %s is closed and release %s consumed its branch '%s': agent %s is obsolete",
            event.workId(), event.version(), event.branch(), event.agentId());
        announce(event);
      }
      obsoleteMergedClosed(checkEvery);
    }
  }

  /** The unconsumed half of {@link #obsoleteReleasedClosed}: asks git, then marks. */
  private void obsoleteMergedClosed(Duration checkEvery) {
    List<AgentWorktree> candidates;
    try {
      candidates =
          QuarkusTransaction.requiringNew()
              .call(() -> agents.findActiveUnconsumedByEntityStatuses(RELEASED_CLOSING_STATUSES));
    } catch (RuntimeException e) {
      LOG.warnf(e, "could not list the closed items' unreleased agents");
      return;
    }
    closedBranchCheckedAt.keySet().retainAll(candidates.stream().map(a -> a.id).toList());
    for (AgentWorktree candidate : candidates) {
      Instant now = Instant.now();
      Instant last = closedBranchCheckedAt.get(candidate.id);
      if (last != null && checkEvery.isPositive() && last.plus(checkEvery).isAfter(now)) {
        continue;
      }
      closedBranchCheckedAt.put(candidate.id, now);
      try {
        if (!holdsNothingBeyondMain(candidate)) {
          continue;
        }
        String branch = candidate.wrapperBranch;
        AgentObsolete event =
            QuarkusTransaction.requiringNew()
                .call(
                    () -> {
                      AgentWorktree agent = agents.findById(candidate.id);
                      if (agent == null
                          || agent.state != AgentState.ACTIVE
                          || agent.branchConsumedAt != null
                          || !isReleasedClosing(agent.entityStatus)
                          || !Objects.equals(branch, agent.wrapperBranch)) {
                        return null;
                      }
                      Instant at = Instant.now();
                      agent.state = AgentState.OBSOLETE;
                      agent.obsoleteAt = at;
                      // Nothing consumed the branch: no version, no commit.
                      return new AgentObsolete(
                          agent.id.toString(),
                          agent.workId,
                          idOf(agent.workspaceId),
                          agent.repositoryId,
                          agent.wrapperBranch,
                          null,
                          null,
                          at);
                    });
        if (event != null) {
          closedBranchCheckedAt.remove(candidate.id);
          LOG.infof(
              "Work item %s is closed and its wrapper branch '%s' holds nothing main lacks: agent"
                  + " %s is obsolete",
              event.workId(), event.branch(), event.agentId());
          announce(event);
        }
      } catch (RuntimeException e) {
        LOG.warnf(e, "Could not tell whether agent %s's wrapper branch is released", candidate.id);
      }
    }
  }

  /**
   * Whether the agent's wrapper branch holds nothing its repository's default branch lacks. False
   * whenever that cannot be told: fail closed, the agent stays ACTIVE.
   */
  private boolean holdsNothingBeyondMain(AgentWorktree agent) {
    try {
      String main = defaultBranchOf(repositories.require(agent.repositoryId));
      return workspaces
          .branchHoldsNothingBeyond(agent.repositoryId, agent.wrapperBranch, main)
          .orElse(false);
    } catch (RuntimeException e) {
      LOG.debugf(e, "could not ask about agent %s's wrapper branch", agent.id);
      return false;
    }
  }

  private static boolean isReleasedClosing(String status) {
    return status != null && RELEASED_CLOSING_STATUSES.contains(status.toUpperCase(Locale.ROOT));
  }

  /**
   * Step 5: OBSOLETE agents of closed items (VERIFIED, DONE or DROPPED), idle long enough, are
   * removed or prompted (D4–D7). One whose daemon reports background work in its harness ({@code
   * busy}) is neither (qits-1233); one its daemon no longer knows is REMOVED. Judged by the item's CURRENT status — the row {@code
   * findLiveByWorkId} returns, which the relay has always kept current — so a stale OBSOLETE row
   * whose own {@code entityStatus} never caught up still heals. OBSOLETE by a close of the item
   * once its wrapper branch's work is released (step 5b, or the release itself, qits-1605), or by
   * a drop of the item (step 5a); a dropped item's agent hears {@link #DROPPED_CLEANUP_PROMPT} and
   * goes as {@link AgentRemoved#DROPPED_IDLE_CLEAN}.
   */
  void cleanUp() {
    synchronized (passLock) {
      Instant idleBefore = Instant.now().minus(cleanupIdle);
      List<AgentWorktree> obsolete =
          QuarkusTransaction.requiringNew().call(() -> agents.findObsolete());
      Map<String, String> currentStatus = currentStatusByWorkId(obsolete);
      lastSkip.keySet().retainAll(obsolete.stream().map(a -> a.id).toList());
      for (AgentWorktree agent : obsolete) {
        try {
          cleanUp(agent, idleBefore, currentStatus);
        } catch (RuntimeException e) {
          LOG.warnf(e, "Could not clean up agent %s", agent.id);
        }
      }
    }
  }

  /** One {@code findLiveByWorkId} lookup per distinct workId of the pass's OBSOLETE agents. */
  private Map<String, String> currentStatusByWorkId(List<AgentWorktree> obsolete) {
    Map<String, String> out = new HashMap<>();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (AgentWorktree agent : obsolete) {
                String workId = agent.workId;
                if (workId == null || out.containsKey(workId)) {
                  continue;
                }
                out.put(
                    workId, agents.findLiveByWorkId(workId).map(a -> a.entityStatus).orElse(null));
              }
            });
    return out;
  }

  static boolean isBetweenPhases(String status) {
    return status != null && BETWEEN_PHASES.contains(status.toUpperCase(Locale.ROOT));
  }

  static boolean isClosed(String status) {
    return status != null && CLOSING_STATUSES.contains(status.toUpperCase(Locale.ROOT));
  }

  private static boolean isDropped(String status) {
    return DROPPED.equalsIgnoreCase(status);
  }

  private void cleanUp(AgentWorktree agent, Instant idleBefore, Map<String, String> currentStatus) {
    String status = currentStatus.get(agent.workId);
    if (status == null) {
      status = agent.entityStatus;
    }
    if (!isClosed(status)) {
      skip(
          agent,
          AgentCleanupDeferred.ITEM_NOT_CLOSED,
          status == null ? "its item has no status" : "its item is " + status + ", not closed",
          false);
      return;
    }
    // Where the agent is comes first (qits-2735): a closed item's agent with no slot, or whose slot
    // is gone, has no harness and no worktree left to protect, so neither a pending turn nor its
    // last activity holds it.
    if (agent.workspaceId == null) {
      markRemoved(
          agent.id, AgentRemoved.OBSOLETE_NEVER_PLACED, false, "obsolete, and never placed");
      return;
    }
    Workspace workspace =
        QuarkusTransaction.requiringNew()
            .call(() -> workspaceRepository.findByIdOptional(agent.workspaceId).orElse(null));
    if (workspace == null || workspace.status != WorkspaceStatus.ACTIVE) {
      markRemoved(
          agent.id,
          AgentRemoved.OBSOLETE_WORKSPACE_GONE,
          false,
          "obsolete, and its workspace is gone");
      return;
    }
    if (!AgentWorktreeGuard.mayHoldWorktree(agent, workspace.id)) {
      // Never started on its slot (qits-2735): no worktree of it is there, whatever the slot's
      // state, and the instruction it was dispatched with is for a closed item.
      removeNeverStarted(agent, workspace);
      return;
    }
    if (agent.lastActivityAt != null && agent.lastActivityAt.isAfter(idleBefore)) {
      skip(agent, AgentCleanupDeferred.RECENTLY_ACTIVE, "it was active within " + cleanupIdle, false);
      return;
    }
    if (agent.pendingText != null && agent.runState != AgentRunState.STOPPED) {
      // A STOPPED agent never hears its pending turn (qits-2735): it is no reason to wait.
      skip(agent, AgentCleanupDeferred.TURN_PENDING, "a turn is still to be said to it", false);
      return;
    }
    if (activity.isResolvable()
        && activity.get().activityOf(agent.id.toString()).orElse(null) == AgentActivityState.BUSY) {
      skip(agent, AgentCleanupDeferred.HARNESS_BUSY, "its harness is busy with a turn", false);
      return;
    }
    if (!daemonLive(workspace.id)) {
      if (workspace.runtimeStatus == WorkspaceRuntimeStatus.FAILED) {
        cleanUpOnFailedSlot(agent, workspace);
        return;
      }
      if (workspace.runtimeStatus == WorkspaceRuntimeStatus.STOPPED) {
        // The check needs the daemon: start the workspace to clean it up.
        startQuietly(workspace.id);
      }
      skip(
          agent,
          AgentCleanupDeferred.DAEMON_NOT_CONNECTED,
          "workspace "
              + workspace.id
              + "'s daemon is not connected ("
              + workspace.runtimeStatus
              + ")",
          false);
      return;
    }
    if (!daemon.isResolvable()) {
      skip(agent, AgentCleanupDeferred.NO_DAEMON_CLIENT, "no daemon client is configured", false);
      return;
    }
    AgentDaemon port = daemon.get();
    AgentDaemon.CleanupAnswer answer = port.cleanupCheck(workspace.id, agent.id.toString());
    if (answer.isUnknownAgent()) {
      // Removed already: a remove whose OK never arrived, or a daemon that lost it (qits-1233).
      markRemoved(agent.id, AgentRemoved.UNKNOWN_TO_DAEMON, false, "its daemon no longer knows it");
      return;
    }
    if (!answer.isFound()) {
      skip(
          agent,
          AgentCleanupDeferred.CHECK_UNANSWERED,
          "its cleanup check went unanswered: " + answer.detail(),
          true);
      return;
    }
    AgentDaemon.CleanupCheck check = answer.check();
    if (check.busy()) {
      // Background work in the harness after its main turn ended (qits-1233): neither removed,
      // which would kill it mid-call, nor prompted, which would type into a working agent.
      skip(agent, AgentCleanupDeferred.BUSY_IN_BACKGROUND, BUSY_IN_BACKGROUND, false);
      return;
    }
    if (check.clean() && !check.delivered() && !isDropped(status)) {
      // Cleanup is tied to finalization (qits-1688): the work is on the git host, in a release
      // that has not reached the default branch yet — not finalized, or superseded by a request
      // that has not finalized. Nothing is lost and nothing is asked; the sweep looks again, and
      // once the release that carries the work reaches the default branch it is delivered. A
      // dropped item's work never reaches it, so for one, clean is enough.
      skip(
          agent,
          AgentCleanupDeferred.IN_RELEASE,
          "its work is in a release that has not reached the default branch: "
              + describeInRelease(check),
          false);
      return;
    }
    if (check.clean()) {
      AgentDaemon.Outcome removed = port.remove(workspace.id, agent.id.toString(), false);
      if (removed == AgentDaemon.Outcome.OK || removed == AgentDaemon.Outcome.UNKNOWN_AGENT) {
        boolean dropped = isDropped(status);
        markRemoved(
            agent.id,
            dropped ? AgentRemoved.DROPPED_IDLE_CLEAN : AgentRemoved.RELEASED_IDLE_CLEAN,
            removed == AgentDaemon.Outcome.OK,
            dropped ? "dropped, idle and clean" : "released, idle and clean");
        return;
      }
      if (removed == AgentDaemon.Outcome.BUSY) {
        // Became busy between the check and the removal: the daemon's refusal says so.
        skip(agent, AgentCleanupDeferred.BUSY_IN_BACKGROUND, BUSY_IN_BACKGROUND, false);
        return;
      }
      if (removed != AgentDaemon.Outcome.REFUSED) {
        skip(
            agent,
            AgentCleanupDeferred.REMOVAL_UNANSWERED,
            "its removal was answered " + removed,
            removed == AgentDaemon.Outcome.UNREACHABLE);
        return;
      }
    }
    if (agent.runState == AgentRunState.STOPPED) {
      // Stopped by a person (qits-2735): the prompt would wait on its row unheard for good. Left,
      // visibly, for whoever stopped it to restart or discard.
      skip(
          agent,
          AgentCleanupDeferred.LEFTOVER_WORK_STOPPED,
          "it holds leftover work and is stopped, so it cannot be prompted: "
              + describe(check)
              + " ("
              + whereItsWorkIs(agent, workspace.id)
              + ")",
          false);
      return;
    }
    // Leftover work: handed back to the agent, never deleted (D5). Prompted again only once the
    // agent has worked since the last prompt, so an agent that cannot fix it is not nagged.
    boolean promptAgain =
        agent.cleanupPromptedAt == null
            || (agent.lastActivityAt != null && agent.lastActivityAt.isAfter(agent.cleanupPromptedAt));
    if (!promptAgain) {
      skip(
          agent,
          AgentCleanupDeferred.LEFTOVER_WORK_PROMPTED,
          "it holds leftover work, was prompted to clean up and has not worked since",
          false);
      return;
    }
    String prompt =
        (isDropped(status) ? DROPPED_CLEANUP_PROMPT : CLEANUP_PROMPT)
            + "\n\nWhat the check found: "
            + describe(check)
            + ".";
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // Locked, as every pending_text writer is (qits-1603).
              AgentWorktree row =
                  agents
                      .findByIdOptional(agent.id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                      .orElseThrow();
              row.pendingText = prompt;
              row.cleanupPromptedAt = Instant.now();
            });
    LOG.infof("Agent %s has leftover work; it is prompted to clean up", agent.id);
  }

  /**
   * Why the sweep left an OBSOLETE agent alone this pass, logged and announced ({@link
   * AgentCleanupDeferred}) once per agent and distinct reason (qits-1233): the sweep runs every few
   * seconds, and a stalled agent used to be stalled without a line. Keyed on the reason WORD, not
   * on {@code detail} (qits-1236): a detail that moves under the same reason — a workspace's runtime
   * status, the item's status — is the same deferral, not a new line and a new event every time it
   * changes. {@code warn} for a daemon that does not answer; INFO otherwise.
   */
  private void skip(AgentWorktree agent, String reason, String detail, boolean warn) {
    if (Objects.equals(lastSkip.put(agent.id, reason), reason)) {
      return;
    }
    if (warn) {
      LOG.warnf("Cleanup leaves agent %s for now: %s", agent.id, detail);
    } else {
      LOG.infof("Cleanup leaves agent %s for now: %s", agent.id, detail);
    }
    announce(
        new AgentCleanupDeferred(
            agent.id.toString(),
            agent.workId,
            idOf(agent.workspaceId),
            agent.repositoryId,
            reason,
            detail,
            Instant.now()));
  }

  /**
   * A closed item's OBSOLETE agent that never started on its slot (qits-2735): no worktree of it
   * is there, so it is removed whatever the slot's state — FAILED, STOPPED or RUNNING — and its
   * pending text goes with it. A live daemon is asked to forget it too, best-effort, in case a
   * start it answered never reached the row; nothing else is asked of a slot that may be down.
   */
  private void removeNeverStarted(AgentWorktree agent, Workspace workspace) {
    boolean stopped = false;
    if (daemonLive(workspace.id) && daemon.isResolvable()) {
      try {
        stopped =
            daemon.get().remove(workspace.id, agent.id.toString(), false) == AgentDaemon.Outcome.OK;
      } catch (RuntimeException e) {
        LOG.debugf(
            e, "Could not ask workspace %s's daemon to forget agent %s", workspace.id, agent.id);
      }
    }
    markRemoved(
        agent.id,
        AgentRemoved.OBSOLETE_NEVER_STARTED,
        stopped,
        "obsolete, and never started on workspace "
            + workspace.id
            + " ("
            + workspace.runtimeStatus
            + ")");
  }

  /**
   * A closed item's OBSOLETE agent, started on a slot that is FAILED with no daemon (qits-2735):
   * its worktree may be in that slot's volume, so the slot is started under {@link #slotStarts}'
   * backoff for the cleanup check to run, and the agent is deferred as {@link
   * AgentCleanupDeferred#SLOT_FAILED}. Once {@link #failedSlotCleanupAfter} has passed since it
   * went OBSOLETE and the slot is still FAILED, it is removed without the check ({@link
   * AgentRemoved#FAILED_SLOT_UNCHECKED}), so the slot is released: a WARN and the event name the
   * slot, the agent, its item and its branch, for anything never pushed to be recovered by hand.
   */
  private void cleanUpOnFailedSlot(AgentWorktree agent, Workspace workspace) {
    Instant since = agent.obsoleteAt != null ? agent.obsoleteAt : agent.createdAt;
    Instant giveUpAt = (since == null ? Instant.now() : since).plus(failedSlotCleanupAfter);
    String where = whereItsWorkIs(agent, workspace.id);
    if (!Instant.now().isBefore(giveUpAt)) {
      String detail =
          "obsolete, and workspace "
              + workspace.id
              + " stayed FAILED ("
              + workspace.runtimeError
              + ") for "
              + failedSlotCleanupAfter
              + ": removed without its cleanup check, so anything it never pushed is lost with the"
              + " slot's volume ("
              + where
              + ")";
      LOG.warnf("Agent %s removed unchecked: %s", agent.id, detail);
      markRemoved(agent.id, AgentRemoved.FAILED_SLOT_UNCHECKED, false, detail);
      return;
    }
    startFailedSlotForCleanup(workspace.id);
    skip(
        agent,
        AgentCleanupDeferred.SLOT_FAILED,
        "workspace "
            + workspace.id
            + " is FAILED ("
            + workspace.runtimeError
            + "): it is started for the cleanup check, and the agent is removed unchecked at "
            + giveUpAt
            + " if it is still FAILED ("
            + where
            + ")",
        true);
  }

  /** Where an OBSOLETE agent's unpushed work would be, for a person to recover it by hand. */
  private static String whereItsWorkIs(AgentWorktree agent, Long slot) {
    String item =
        agent.entityId != null && !agent.entityId.isBlank() ? agent.entityId : agent.workId;
    return "slot " + slot + ", agent " + agent.id + ", item " + item + ", branch "
        + agent.wrapperBranch;
  }

  /**
   * <b>A slot whose every agent is STOPPED gives its lease back</b> (qits-3174). A STOPPED agent
   * holds no slot (epic qits-1667), but its TARGET workspace kept its container and its WORKSPACE
   * lease, so {@link AgentSlots} read it HELD, qits-projects counted it running and the targets had
   * that lease less to grant, with nothing to tell anyone. So a live (QUEUED, PROVISIONING or
   * RUNNING) TARGET slot workspace, not an admin one, whose live agents are all ACTIVE and STOPPED
   * — an OBSOLETE one still needs the container for its cleanup — is stopped through the graceful
   * {@link WorkspaceService#stopContainer} by {@link #PROVISION_FAILURES_BY} once it has stood so
   * for {@link #stoppedSlotReleaseAfter}: the lease is ended, the volume kept, and the row reads
   * STOPPED with no lease, so its agents read {@link
   * eu.wohlben.qits.workspaces.dto.AgentSlot#NONE}. qits-projects' capacity-opened scan tells the
   * desk the lease is free. A restart, a person's prompt or a dispatch brings the slot up again
   * ({@link #bringUp}, {@link #startSlotForTurn}).
   *
   * <p>The grace is held in memory per slot ({@link #stoppedSlotSince}): a slot that stops
   * qualifying is forgotten and starts it again, a restart of this service only delays a release,
   * and a stop that fails is tried again one grace later. Negative: off.
   */
  void releaseStoppedSlots() {
    releaseStoppedSlots(Instant.now());
  }

  /** {@link #releaseStoppedSlots()} as if it were {@code now}: the grace, for the tests. */
  void releaseStoppedSlots(Instant now) {
    synchronized (passLock) {
      if (stoppedSlotReleaseAfter.isNegative()) {
        stoppedSlotSince.clear();
        return;
      }
      List<Workspace> candidates =
          QuarkusTransaction.requiringNew()
              .call(
                  () ->
                      workspaceRepository.findActiveSlots().stream()
                          .filter(this::onlyStoppedAgents)
                          .toList());
      Set<Long> ids = new HashSet<>();
      candidates.forEach(w -> ids.add(w.id));
      stoppedSlotSince.keySet().retainAll(ids);
      for (Workspace slot : candidates) {
        Instant since = stoppedSlotSince.computeIfAbsent(slot.id, id -> now);
        if (since.plus(stoppedSlotReleaseAfter).isAfter(now)) {
          continue;
        }
        // Read again just before the stop: an agent restarted, prompted or placed there since keeps
        // it. One that comes in after this check yields its row back and is brought up again.
        boolean still =
            QuarkusTransaction.requiringNew()
                .call(
                    () ->
                        workspaceRepository
                            .findActiveById(slot.id)
                            .filter(this::onlyStoppedAgents)
                            .isPresent());
        if (!still) {
          stoppedSlotSince.remove(slot.id);
          continue;
        }
        try {
          workspaces.stopContainer(slot.id, PROVISION_FAILURES_BY);
          stoppedSlotSince.remove(slot.id);
          LOG.infof(
              "Workspace %s stopped and its lease given back: every agent in it is STOPPED",
              slot.id);
        } catch (RuntimeException e) {
          stoppedSlotSince.put(slot.id, now);
          LOG.warnf(
              "Could not give back the lease of workspace %s, whose agents are all STOPPED; tried"
                  + " again in %s: %s",
              slot.id,
              stoppedSlotReleaseAfter,
              e.getMessage());
        }
      }
    }
  }

  /**
   * Whether {@code workspace} is a live, non-admin TARGET slot whose live agents are all ACTIVE and
   * STOPPED, at least one of them ({@link #releaseStoppedSlots}). In a transaction.
   */
  private boolean onlyStoppedAgents(Workspace workspace) {
    if (workspace.branch != null
        || workspace.admin
        || workspace.placement != WorkspacePlacement.TARGET
        || !(workspace.runtimeStatus == WorkspaceRuntimeStatus.QUEUED
            || workspace.runtimeStatus == WorkspaceRuntimeStatus.PROVISIONING
            || workspace.runtimeStatus == WorkspaceRuntimeStatus.RUNNING)) {
      return false;
    }
    List<AgentWorktree> live = agents.findLiveByWorkspace(workspace.id);
    return !live.isEmpty()
        && live.stream()
            .allMatch(a -> a.state == AgentState.ACTIVE && a.runState == AgentRunState.STOPPED);
  }

  /**
   * Step 6: a slot workspace with no live agent goes (D2), container, volume and credential — but
   * one a queued agent is to start over again in place is kept (qits-3002, {@link #ownFailedSlot}).
   */
  void removeEmptyWorkspaces() {
    synchronized (passLock) {
      Instant orphanBefore = Instant.now().minus(ORPHAN_SLOT_GRACE);
      List<Workspace> empty =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    List<Workspace> out = new ArrayList<>();
                    // Kept for a queued agent to start over again in place (qits-3002).
                    Set<Long> kept = new HashSet<>();
                    for (AgentWorktree queued : agents.findQueued()) {
                      Workspace own = ownFailedSlot(queued);
                      if (own != null) {
                        kept.add(own.id);
                      }
                    }
                    for (Workspace workspace : workspaceRepository.findActiveSlots()) {
                      if (kept.contains(workspace.id)) {
                        continue;
                      }
                      List<AgentWorktree> all = agents.findByWorkspace(workspace.id);
                      boolean anyLive = all.stream().anyMatch(a -> a.state != AgentState.REMOVED);
                      if (anyLive) {
                        continue;
                      }
                      boolean neverUsed = all.isEmpty();
                      if (neverUsed
                          && workspace.createdAt != null
                          && workspace.createdAt.isAfter(orphanBefore)) {
                        continue;
                      }
                      out.add(workspace);
                    }
                    return out;
                  });
      for (Workspace slot : empty) {
        Long id = slot.id;
        try {
          // A @Transactional method: it has committed once it returns.
          workspaces.discardWorkspace(id, "Removed: its last agent was removed (qits-1152, D2).", true);
          lastSlotRemovalFailure.remove(id);
          LOG.infof("Workspace %s removed: no agent left in it", id);
          announce(
              new WorkspaceRemoved(
                  idOf(id), slot.repositoryId, WorkspaceRemoved.NO_AGENT_LEFT, Instant.now()));
        } catch (RuntimeException e) {
          // Once per slot and message (qits-2735): a discard that keeps failing stays visible
          // without a stack trace every pass.
          String why = String.valueOf(e.getMessage());
          if (!Objects.equals(lastSlotRemovalFailure.put(id, why), why)) {
            LOG.warnf(e, "Could not remove empty workspace %s", id);
          } else {
            LOG.debugf("Still could not remove empty workspace %s: %s", id, why);
          }
        }
      }
    }
  }

  // --- helpers ------------------------------------------------------------------------------------

  /** A dispatch or a delivery wants the agent's workspace up: a stopped or failed one is started. */
  private void bringUp(AgentWorktree agent) {
    if (agent.workspaceId == null) {
      return;
    }
    Workspace workspace =
        QuarkusTransaction.requiringNew()
            .call(() -> workspaceRepository.findActiveById(agent.workspaceId).orElse(null));
    if (workspace == null || daemonLive(workspace.id)) {
      return;
    }
    if (workspace.runtimeStatus == WorkspaceRuntimeStatus.STOPPED
        || workspace.runtimeStatus == WorkspaceRuntimeStatus.FAILED) {
      startQuietly(workspace.id);
    }
  }

  /**
   * A pass's {@link #bringUp} (qits-2265): {@code workspace} has no daemon, and {@code agent} —
   * RUNNING, or YIELDED with a turn — is to be started there. A STOPPED row whose lease is over is
   * asked, and so is a FAILED one, lease or not: a restart that failed (no daemon dialed home) still
   * names a lease running on the target, and the start retires it. A QUEUED, PROVISIONING or
   * STARTING row is starting already, and a STOPPED one still naming its lease is ENDING, its ENDED
   * a pass away (a start then would wait out the ending under the pass lock). A FAILED slot that
   * holds none of the agent's work never gets here: {@link #drive} requeues the agent. Read again,
   * an agent a person stopped, or one the stop yielded meanwhile with nothing to hear, asks
   * nothing. The ask is throttled per slot ({@link #slotStarts}), its wait growing across failed
   * retries.
   */
  private void startSlotForTurn(AgentWorktree agent, Workspace workspace) {
    boolean stopped =
        workspace.runtimeStatus == WorkspaceRuntimeStatus.STOPPED && workspace.leaseId == null;
    if (!stopped && workspace.runtimeStatus != WorkspaceRuntimeStatus.FAILED) {
      return;
    }
    AgentWorktree fresh = require(agent.id);
    if (halted(fresh)
        || !Objects.equals(fresh.workspaceId, workspace.id)
        || !(fresh.runState == AgentRunState.RUNNING
            || (fresh.runState == AgentRunState.YIELDED && fresh.pendingText != null))) {
      return;
    }
    Instant now = Instant.now();
    Requeued asked = slotStarts.get(workspace.id);
    if (asked != null && asked.notBefore().isAfter(now)) {
      return;
    }
    // The ask itself is the first in a row: the next waits REQUEUE_BACKOFF, and further ones more.
    Requeued next =
        asked == null ? new Requeued(1, now.plus(REQUEUE_BACKOFF)) : again(asked, now);
    slotStarts.put(workspace.id, next);
    LOG.infof(
        "Agent %s has %s in %s workspace %s: starting it%s",
        agent.id,
        fresh.pendingText != null ? "a turn to hear" : "a start to make",
        stopped ? "stopped" : "failed",
        workspace.id,
        next.times() > 1 ? " again (ask " + next.times() + " in a row)" : "");
    // Off the pass (qits-2265): a FAILED row's start retires its lease and may wait out
    // ENDING_DEADLINE for it, which must not hold passLock. The backoff above is already counted.
    // A request context of its own, as a door's start has: a DIRECT row is resolved through the
    // request-scoped session.
    submitSlotStart(workspace.id);
  }

  /** {@link #startQuietly} off the pass, in a request context of its own (qits-2265). */
  private void submitSlotStart(Long slot) {
    slotStarter.submit(
        () -> {
          ManagedContext request = Arc.container().requestContext();
          request.activate();
          try {
            startQuietly(slot);
          } finally {
            request.terminate();
          }
        });
  }

  /**
   * The cleanup sweep's start of a FAILED slot that may hold an OBSOLETE agent's worktree
   * (qits-2735), so its cleanup check can run: off the pass, as {@link #startSlotForTurn}'s, and
   * under the same per-slot backoff ({@link #slotStarts}), so a slot that keeps failing is asked
   * with a growing wait and never every pass. True when a start was asked this time.
   */
  private boolean startFailedSlotForCleanup(Long slot) {
    Instant now = Instant.now();
    Requeued asked = slotStarts.get(slot);
    if (asked != null && asked.notBefore().isAfter(now)) {
      return false;
    }
    slotStarts.put(
        slot, asked == null ? new Requeued(1, now.plus(REQUEUE_BACKOFF)) : again(asked, now));
    submitSlotStart(slot);
    return true;
  }

  /**
   * A live slot's container was stopped (qits-2265): by a person's or the desk's stop-container,
   * or by its lease ending or exiting under it. Its RUNNING agents are YIELDED — the harness went
   * with the container — announced {@code AgentYielded}, and forgotten as started, so the turn that
   * wakes one brings the slot up ({@link #startSlotForTurn}) and starts it afresh rather than
   * typing into a harness that is gone. STOPPED, QUEUED and YIELDED agents are left as they are,
   * and a stopped agent stays stopped: no pass starts it or its slot. Then {@code
   * WorkspaceStopped}, naming every live agent the slot hosted. After the firing transaction
   * committed.
   */
  void onContainerStopped(
      @Observes(during = TransactionPhase.AFTER_SUCCESS) WorkspaceContainerStopped stopped) {
    try {
      List<AgentWorktree> live =
          QuarkusTransaction.requiringNew()
              .call(() -> agents.findLiveByWorkspace(stopped.rowId()));
      boolean yieldedAny = false;
      for (AgentWorktree agent : live) {
        if (agent.runState != AgentRunState.RUNNING || !writeYield(agent.id)) {
          continue;
        }
        yieldedAny = true;
        started.remove(agent.id);
        pendingSince.remove(agent.id);
        LOG.infof(
            "Agent %s yielded: workspace %s was stopped (%s)",
            agent.id, stopped.rowId(), stopped.reason());
        announce(
            new AgentYielded(
                agent.id.toString(),
                agent.workId,
                idOf(stopped.rowId()),
                agent.repositoryId,
                Instant.now()));
      }
      // Asked afresh: whatever backoff an earlier ask left is not this stop's.
      slotStarts.remove(stopped.rowId());
      announce(
          new WorkspaceStopped(
              idOf(stopped.rowId()),
              stopped.repositoryId(),
              stopped.stoppedBy(),
              stopped.reason(),
              live.stream().map(a -> a.id.toString()).toList(),
              Instant.now()));
      if (yieldedAny) {
        changePublisher.fire(
            stopped.repositoryId(), stopped.rowId(), WorkspaceChangeHint.Topic.AGENTS);
      }
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not yield the agents of stopped workspace %s", stopped.rowId());
    }
  }

  private void startQuietly(Long workspaceId) {
    try {
      workspaces.beginEnsureContainer(workspaceId);
    } catch (RuntimeException refused) {
      LOG.debugf(refused, "Could not start workspace %s", workspaceId);
    }
  }

  private boolean daemonLive(Long workspaceId) {
    return liveness.isResolvable() && liveness.get().isDaemonLive(workspaceId);
  }

  /**
   * The activity an {@link AgentActivityChanged} says: what the agent doors show for it ({@link
   * AgentActivityView#reportedActivityOf}), else what the flip itself says — IDLE while it waits
   * for input, BUSY once it does not.
   */
  private String activityWord(UUID id, boolean awaitingInput) {
    if (activity.isResolvable()) {
      try {
        Optional<AgentActivityState> reported = activity.get().reportedActivityOf(id.toString());
        if (reported.isPresent()) {
          return reported.get().name();
        }
      } catch (RuntimeException unreadable) {
        LOG.debugf("No activity reading for agent %s: %s", id, unreadable.getMessage());
      }
    }
    return awaitingInput ? AgentActivityState.IDLE.name() : AgentActivityState.BUSY.name();
  }

  /** A row no start may run: stopped by a person or the desk, or removed. */
  private static boolean halted(AgentWorktree row) {
    return row.runState == AgentRunState.STOPPED || row.state == AgentState.REMOVED;
  }

  /** {@code event} to the lifecycle port; call it only once the write it reports committed. */
  private void announce(QitsEvent event) {
    LifecycleAnnouncer.announce(lifecycle, event);
  }

  /** A workspace row id as the events carry it; null stays null, and is no key on the wire. */
  private static String idOf(Long id) {
    return id == null ? null : id.toString();
  }

  /** The resume of {@code agent}, built inside the transaction that wrote it, announced after. */
  private static AgentResumed resumed(AgentWorktree agent, String reason, Instant at) {
    return new AgentResumed(
        agent.id.toString(), agent.workId, idOf(agent.workspaceId), agent.repositoryId, reason, at);
  }

  /** The placed, live agents by workspace, in one read. Called inside a transaction. */
  private Map<Long, List<AgentWorktree>> placedByWorkspace() {
    Map<Long, List<AgentWorktree>> byWorkspace = new LinkedHashMap<>();
    for (AgentWorktree agent : agents.findPlacedLive()) {
      byWorkspace.computeIfAbsent(agent.workspaceId, id -> new ArrayList<>()).add(agent);
    }
    return byWorkspace;
  }

  /**
   * What a removal that flipped the row hands on: the token to delete, the event, and whether its
   * wait is relayed as over (with the session it was in).
   */
  private record Removal(String tokenId, AgentRemoved event, boolean relayNotWaiting, String sessionId) {}

  /**
   * REMOVED: the row stays as history; the credential and the prompt draft go. Announced ({@link
   * AgentRemoved}) only by the call that flipped the row, after its commit. A waiting agent's wait
   * ends with it: relayed to qits-projects as not waiting ({@link #CAUSE_REMOVED}, qits-1274), unless
   * another live agent of the item waits — removing an OBSOLETE agent never clears the current one's.
   *
   * @param reason one of {@link AgentRemoved}'s reason words
   * @param harnessStopped whether the daemon answered this removal OK
   * @param detail the sentence logged and announced
   */
  void markRemoved(UUID id, String reason, boolean harnessStopped, String detail) {
    markRemoved(id, reason, harnessStopped, detail, null);
  }

  /**
   * As {@link #markRemoved(UUID, String, boolean, String)}, naming the caller who discarded the
   * agent.
   *
   * @param discardedBy the token subject of the caller who discarded the agent (only meaningful
   *     for {@link AgentRemoved#DISCARDED}); null for every other reason and null when unknown
   */
  void markRemoved(UUID id, String reason, boolean harnessStopped, String detail, String discardedBy) {
    Removal removal =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  // Locked, so a placement in flight either lands first or sees REMOVED (qits-1667).
                  AgentWorktree row =
                      agents
                          .findByIdOptional(id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                          .orElse(null);
                  if (row == null || row.state == AgentState.REMOVED) {
                    return null;
                  }
                  String held = row.commissionedTokenId;
                  boolean wasWaiting = row.waitingSince != null;
                  row.waitingSince = null;
                  boolean relay =
                      wasWaiting
                          && agents.findLiveAllByWorkId(row.workId).stream()
                              .noneMatch(other -> !other.id.equals(id) && other.waitingSince != null);
                  row.state = AgentState.REMOVED;
                  row.removedAt = Instant.now();
                  if (row.runState == AgentRunState.RUNNING) {
                    row.runState = AgentRunState.YIELDED;
                  }
                  row.commissionedTokenId = null;
                  row.commissionedTokenSubject = null;
                  row.commissionedToken = null;
                  row.pendingText = null;
                  attachments.deleteByAgentId(id);
                  drafts.deleteByAgentId(id);
                  return new Removal(
                      held == null ? "" : held,
                      new AgentRemoved(
                          id.toString(),
                          row.workId,
                          idOf(row.workspaceId),
                          row.repositoryId,
                          reason,
                          harnessStopped,
                          detail,
                          discardedBy,
                          row.removedAt),
                      relay,
                      row.sessionId);
                });
    started.remove(id);
    pendingSince.remove(id);
    requeued.remove(id);
    lastSkip.remove(id);
    if (removal == null) {
      return;
    }
    LOG.infof("Agent %s removed: %s", id, detail);
    announce(removal.event());
    deleteToken(removal.tokenId());
    if (removal.relayNotWaiting()) {
      // No label: its OPEN waits are cancelled by the next sweep, and must not outlive it on the
      // item (qits-1460).
      waits.relayEnded(removal.event().workId(), CAUSE_REMOVED, removal.sessionId(), Instant.now());
    }
  }

  /**
   * The agent's own credential (D3, D18): a workspace-kind token whose Git refs are the agent's
   * wrapper branch and every branch that starts with it and a dash. Minted only where a token can
   * be spent — through an edge plane — and stored on the row, so a daemon restart can be handed the
   * same one. Best-effort: an agent with no token of its own runs on its workspace's credential.
   */
  void mintToken(UUID id) {
    if (!commissioner.isResolvable()) {
      return;
    }
    try {
      addressPlanes.plane();
    } catch (EdgePlaneUnconfigured noEdge) {
      LOG.debugf("No edge plane: agent %s is minted no credential of its own", id);
      return;
    }
    AgentWorktree agent = require(id);
    if (agent.holdsToken() || agent.state == AgentState.REMOVED) {
      return;
    }
    String projectId = projectOf(agent.repositoryId);
    Optional<WorkspaceToken> minted;
    try {
      minted =
          commissioner
              .get()
              .commissionAgentToken(id.toString(), projectId, GitRefs.read(agent.gitRefs), agent.admin);
    } catch (RuntimeException failed) {
      LOG.warnf("Could not mint agent %s's credential; it is tried again: %s", id, failed.getMessage());
      return;
    }
    if (minted.isEmpty()) {
      return;
    }
    WorkspaceToken token = minted.get();
    boolean stored =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  AgentWorktree row = agents.findById(id);
                  if (row == null || row.holdsToken() || row.state == AgentState.REMOVED) {
                    return false;
                  }
                  row.commissionedTokenId = token.tokenId();
                  row.commissionedTokenSubject = token.subject();
                  row.commissionedToken = token.token();
                  return true;
                });
    if (!stored) {
      deleteToken(token.tokenId());
    }
  }

  private void deleteToken(String tokenId) {
    if (tokenId == null || tokenId.isBlank() || !commissioner.isResolvable()) {
      return;
    }
    try {
      commissioner.get().deleteToken(tokenId);
    } catch (RuntimeException e) {
      LOG.warnf("Could not delete agent token %s; the reconcile will reap it: %s", tokenId, e.toString());
    }
  }

  /**
   * The harness environment the agent's credential rides in, and nowhere else (D18), and the agent's
   * own commit identity (qits-1666): the container's env carries only the platform's, since several
   * agents share one container.
   */
  Map<String, String> agentEnv(AgentWorktree agent) {
    Map<String, String> env = new LinkedHashMap<>();
    if (agent.holdsToken() && agent.commissionedToken != null) {
      env.put("QITS_TOKEN", agent.commissionedToken);
      env.put("QITS_TOKEN_SUBJECT", agent.commissionedTokenSubject);
    }
    env.putAll(gitIdentity.forAgent(agent.id.toString(), platformDomain()));
    return env;
  }

  /** {@code qits.<domain>}, or null when no public domain is configured. */
  private String platformDomain() {
    try {
      return addressPlanes.plane().platformDomain();
    } catch (EdgePlaneUnconfigured noDomain) {
      return null;
    }
  }

  /** {@code [refs/heads/<wrapper>, refs/heads/<wrapper>-*]}, never the default branch (D22). */
  static List<String> gitRefsFor(String wrapperBranch, String defaultBranch) {
    return GitRefs.withoutDefaultBranch(
        GitRefs.validated(List.of(GitRefs.of(wrapperBranch), GitRefs.of(wrapperBranch) + "-*")),
        defaultBranch);
  }

  /** The project of {@code repositoryId}; null when qits-projects cannot name it. Never throws. */
  String projectOf(String repositoryId) {
    try {
      return repositories.find(repositoryId).map(RepositoryLookup.RepositoryView::projectId).orElse(null);
    } catch (RuntimeException registryDidNotAnswer) {
      return null;
    }
  }

  private static String defaultBranchOf(RepositoryLookup.RepositoryView repository) {
    return repository.mainBranch() == null || repository.mainBranch().isBlank()
        ? "master"
        : repository.mainBranch();
  }

  /**
   * {@link #mark}'s one row-write, shared by a live agent and a REMOVED one (qits-1779): the
   * blocked-only branch writes the three block columns directly, as {@link #markBlocked} always
   * did, else {@link #applyFacts} writes title, status and the block together. Callers decide
   * separately whether the row also gets a daemon call, an attention reevaluation or a place in the
   * answer — this only ever writes the row.
   */
  private static void applyMark(
      AgentWorktree agent, EntityFacts facts, String blockSource, String blockedBy, boolean blockedOnly) {
    if (blockedOnly) {
      agent.entityBlocked = facts.blocked();
      agent.blockSource = trimmed(blockSource);
      agent.blockAuthor = trimmed(blockedBy);
      stampBlockTime(agent, Instant.now());
    } else {
      applyFacts(agent, facts, blockSource, blockedBy);
    }
  }

  /**
   * A dispatch passes no block source and no author: its block, if any, reads as explicit and set
   * by somebody else, which is the side that does not nudge.
   */
  private static void applyFacts(
      AgentWorktree agent, EntityFacts facts, String blockSource, String blockedBy) {
    if (facts == null) {
      return;
    }
    EntityFacts normalized = facts.normalized();
    if (normalized.title() != null) {
      agent.entityTitle = normalized.title();
    }
    if (normalized.status() != null) {
      agent.entityStatus = normalized.status();
    }
    agent.entityBlocked = normalized.blocked();
    agent.blockSource = trimmed(blockSource);
    agent.blockAuthor = trimmed(blockedBy);
    stampBlockTime(agent, Instant.now());
  }

  /**
   * {@code blocked_at} (epic qits-1681): when an explicit block ({@code EXPLICIT} or {@code BOTH})
   * began. Set when the block turns explicit and none is recorded; kept while it stays explicit;
   * cleared when it ends or only the derived {@code AGENT_WAITING} block is left, so the next
   * explicit block is timed from its own start.
   */
  static void stampBlockTime(AgentWorktree agent, Instant now) {
    if (AgentAttention.explicitlyBlocked(agent)) {
      if (agent.blockedAt == null) {
        agent.blockedAt = now.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
      }
    } else {
      agent.blockedAt = null;
    }
  }

  static String describe(AgentDaemon.CleanupCheck check) {
    List<String> parts = new ArrayList<>();
    if (!check.dirty().isEmpty()) {
      parts.add("uncommitted changes in " + String.join(", ", check.dirty()));
    }
    for (AgentDaemon.CleanupCheck.Unpushed unpushed : check.unpushed()) {
      parts.add(
          unpushed.commits()
              + " unpushed commit(s) in "
              + unpushed.repository()
              + (unpushed.branch() == null ? " on a detached HEAD" : " on " + unpushed.branch()));
    }
    return parts.isEmpty() ? "nothing it could name" : String.join("; ", parts);
  }

  private static String describeInRelease(AgentDaemon.CleanupCheck check) {
    List<String> parts = new ArrayList<>();
    for (AgentDaemon.CleanupCheck.Unpushed held : check.inRelease()) {
      parts.add(
          held.commits()
              + " commit(s) in "
              + held.repository()
              + (held.branch() == null ? " on a detached HEAD" : " on " + held.branch()));
    }
    return parts.isEmpty() ? "nothing it could name" : String.join("; ", parts);
  }

  private AgentWorktree require(UUID id) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                agents
                    .findByIdOptional(id)
                    .orElseThrow(() -> new NotFoundException("Agent not found: " + id)));
  }

  private AgentDto view(AgentWorktree agent) {
    return views(List.of(agent)).get(0);
  }

  private List<AgentDto> views(List<AgentWorktree> rows) {
    if (rows.isEmpty()) {
      return List.of();
    }
    Map<UUID, List<AgentDto.Branch>> pushed = new HashMap<>();
    QuarkusTransaction.requiringNew()
        .call(() -> agentBranches.findByAgents(rows.stream().map(a -> a.id).toList()))
        .forEach(
            (AgentBranch b) ->
                pushed
                    .computeIfAbsent(b.key.agentId, id -> new ArrayList<>())
                    .add(new AgentDto.Branch(b.key.repositoryId, b.key.branch, b.sha, b.pushedAt)));
    // One read of every listed agent's OPEN waits, oldest first: the labels and the waits both.
    List<AgentWait> open =
        QuarkusTransaction.requiringNew()
            .call(() -> waitRows.findOpenByAgents(rows.stream().map(a -> a.id).toList()));
    Map<UUID, AgentWaits.WaitingOn> waitingOn = AgentWaits.waitingOnOf(open);
    Map<UUID, List<WaitView>> openWaits = new HashMap<>();
    for (AgentWait wait : open) {
      openWaits
          .computeIfAbsent(wait.agentId, id -> new ArrayList<>())
          .add(WaitView.of(AgentWaits.view(wait)));
    }
    // One read of every listed agent's slot, and one liveness look per slot, for the phase
    // (qits-2007).
    // The same read says whether each slot holds its lease (qits-2573).
    Map<Long, AgentPhases.Slot> slots = new HashMap<>();
    Map<Long, AgentSlots.Workspace> leases = new HashMap<>();
    QuarkusTransaction.requiringNew()
        .call(
            () ->
                workspaceRepository.findActiveByIds(
                    rows.stream().map(a -> a.workspaceId).filter(Objects::nonNull).toList()))
        .forEach(
            w -> {
              slots.put(w.id, new AgentPhases.Slot(w.runtimeStatus, w.queuedAt, w.runtimeError));
              leases.put(
                  w.id, new AgentSlots.Workspace(w.placement, w.leaseId, w.targetId, w.runtimeStatus));
            });
    Map<Long, Boolean> connected = new HashMap<>();
    slots.keySet().forEach(id -> connected.put(id, daemonLive(id)));
    return rows.stream()
        .map(
            a -> {
              AgentActivityState reported =
                  a.state == AgentState.REMOVED || !activity.isResolvable()
                      ? null
                      // The reported state, not the raw one (qits-1601): an agent whose turn
                      // ended while its own subagent still runs is working, not stalled. The
                      // gates in drive and cleanup keep the raw activityOf.
                      : activity.get().reportedActivityOf(a.id.toString()).orElse(null);
              AgentPhases.Reading phase =
                  AgentPhases.of(
                      a.state,
                      a.runState,
                      a.queuedAt != null ? a.queuedAt : a.createdAt,
                      a.workspaceId == null ? null : slots.get(a.workspaceId),
                      a.workspaceId != null && connected.getOrDefault(a.workspaceId, false),
                      a.placedAt,
                      a.startedAt,
                      started.containsKey(a.id),
                      reported);
              return new AgentDto(
                    a.id.toString(),
                    a.workspaceId,
                    a.repositoryId,
                    a.workId,
                    a.entityId,
                    a.ticketId,
                    a.epicId,
                    a.wrapperBranch,
                    pushed.getOrDefault(a.id, List.of()),
                    a.state,
                    a.runState,
                    a.admin,
                    a.harness,
                    a.sessionId,
                    a.entityTitle,
                    a.entityStatus,
                    a.entityBlocked,
                    reported,
                    a.waitingSince,
                    waitingOn.containsKey(a.id) ? waitingOn.get(a.id).labels() : null,
                    waitingOn.containsKey(a.id) ? waitingOn.get(a.id).since() : null,
                    a.lastActivityAt,
                    a.createdAt,
                    a.obsoleteAt,
                    a.removedAt,
                    a.startRefusal,
                    a.startRefusedAt,
                    openWaits.getOrDefault(a.id, List.of()),
                    a.attentionCode == null || a.state != AgentState.ACTIVE
                        ? null
                        : new AgentDto.Attention(
                            a.attentionCode,
                            a.attentionReason,
                            a.attentionSince,
                            a.attentionWaitId == null ? null : a.attentionWaitId.toString()),
                    a.blockedAt,
                    a.deskAskedAt,
                    phase.phase(),
                    phase.since(),
                    phase.detail(),
                    AgentSlots.of(
                        a.state,
                        a.runState,
                        a.workspaceId != null,
                        a.workspaceId == null ? null : leases.get(a.workspaceId)));
            })
        .toList();
  }

  /** Whether this process has started the agent on its workspace's current daemon connection. */
  public boolean isStarted(UUID id) {
    return started.containsKey(id);
  }

  /**
   * The wait {@link #slotStarts} holds for {@code workspaceRowId} is over, as if its time had
   * passed: the next pass may ask again, and the ask counts on from the row's tally (qits-2265).
   */
  void pastSlotStartBackoff(Long workspaceRowId) {
    slotStarts.computeIfPresent(
        workspaceRowId, (id, asked) -> new Requeued(asked.times(), Instant.now().minusSeconds(1)));
  }

  static UUID parse(String id) {
    if (id == null || id.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(id.trim());
    } catch (IllegalArgumentException notAnAgent) {
      return null;
    }
  }

  private static String trimmed(String value) {
    if (value == null) {
      return null;
    }
    String t = value.trim();
    return t.isEmpty() ? null : t;
  }
}
