package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.selection.EventSelection;
import eu.wohlben.qits.workspaces.dto.AgentDto;
import eu.wohlben.qits.workspaces.dto.AgentPhase;
import eu.wohlben.qits.workspaces.dto.AgentSlot;
import eu.wohlben.qits.workspaces.entity.AgentRunState;
import eu.wohlben.qits.workspaces.entity.AgentState;
import eu.wohlben.qits.workspaces.entity.AgentWorktree;
import eu.wohlben.qits.workspaces.entity.Workspace;
import eu.wohlben.qits.workspaces.entity.WorkspacePlacement;
import eu.wohlben.qits.workspaces.entity.WorkspaceRuntimeStatus;
import eu.wohlben.qits.workspaces.entity.WorkspaceStatus;
import eu.wohlben.qits.workspaces.error.BadRequestException;
import eu.wohlben.qits.workspaces.error.ConflictException;
import eu.wohlben.qits.workspaces.events.AgentCleanupDeferred;
import eu.wohlben.qits.workspaces.events.AgentHarnessExited;
import eu.wohlben.qits.workspaces.events.AgentNudged;
import eu.wohlben.qits.workspaces.events.AgentObsolete;
import eu.wohlben.qits.workspaces.events.AgentRemoved;
import eu.wohlben.qits.workspaces.events.AgentRequeued;
import eu.wohlben.qits.workspaces.events.AgentStopped;
import eu.wohlben.qits.workspaces.events.AgentResumed;
import eu.wohlben.qits.workspaces.events.AgentStarted;
import eu.wohlben.qits.workspaces.events.AgentYielded;
import eu.wohlben.qits.workspaces.events.WorkspaceStopped;
import eu.wohlben.qits.workspaces.persistence.AgentBranchRepository;
import eu.wohlben.qits.workspaces.persistence.AgentWorktreeRepository;
import eu.wohlben.qits.workspaces.persistence.WorkspaceRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link AgentService} (qits-1152) on a real database: dispatch and placement, the scheduler's
 * start, turn, yield (a row change only, qits-1212) and resume, a release making an agent obsolete, and the cleanup sweep (D4–D7).
 * The daemon is {@link FakeAgentDaemon}; admin agents are used where a slot is needed, because a
 * DIRECT admin workspace needs no lease.
 */
@QuarkusTest
public class AgentServiceTest {

  @Inject FakeAgentWaitingReporter reporter;

  @Inject FakeWorkItemBlocker blocker;

  @Inject AgentService service;
  @Inject AgentWorktreeRepository agents;
  @Inject AgentBranchRepository branches;
  @Inject WorkspaceRepository workspaces;
  @Inject FakeTargetPlacement targets;
  @Inject FakeRepositoryLookup repositories;
  @Inject FakeAgentDaemon daemon;
  @Inject FakeWorkspaceDaemonLiveness liveness;
  @Inject FakeCredentialCommissioner commissioner;
  @Inject RecordingLifecycleAnnouncer announced;
  @Inject AgentWaits waits;
  @Inject FakeAgentActivityView activityView;
  @Inject WorkspaceService workspaceService;

  @ConfigProperty(name = "qits.test.origins-dir")
  String originsDir;

  private String repoId;

  /** The agents a capacity test wrote, removed after it (qits-1228). */
  private final List<UUID> createdAgents = new ArrayList<>();

  @BeforeEach
  void setUp() {
    daemon.reset();
    commissioner.reset();
    repoId = "agents-" + UUID.randomUUID().toString().substring(0, 8);
    repositories.register(repoId, "main");
    QuarkusMock.installMockForType(
        new WorkspaceAddressPlanes() {
          @Override
          public WorkspaceAddressPlane plane() {
            return WorkspaceAddressPlane.of("example.test", List.of("registry.dev.localhost:8080"));
          }
        },
        WorkspaceAddressPlanes.class);
    // A lease of this service waits already, so a regular agent queues rather than getting a new
    // workspace (AgentService.targetCapacity) unless a test frees the capacity (noLeaseWaits).
    branchRow(WorkspaceRuntimeStatus.QUEUED);
  }

  @AfterEach
  void tearDown() {
    // Every agent of this test's wrapper is retired: a QUEUED or placed one outlives the class and
    // is placed by a later pass, eating runner capacity another test sized (qits-1233 made an agent
    // in a FAILED workspace queue again rather than strand there, which is how this showed).
    List<UUID> left =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    agents.list("repositoryId = ?1 and state <> ?2", repoId, AgentState.REMOVED)
                        .stream()
                        .map(a -> a.id)
                        .toList());
    left.forEach(id -> service.markRemoved(id, AgentRemoved.DISCARDED, false, "the test is over"));
    commissioner.reset();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              createdAgents.forEach(agents::deleteById);
              // A TARGET row left waiting keeps every later test's agents from getting a slot
              // (AgentService.targetCapacity): none of this test's may outlive it.
              workspaces.findActiveByRepositoryId(repoId).stream()
                  .filter(w -> w.placement == WorkspacePlacement.TARGET)
                  .forEach(w -> w.status = WorkspaceStatus.ABANDONED);
            });
    createdAgents.clear();
    targets.reset();
  }

  private AgentService.Dispatch dispatch(String workId, boolean admin, String instruction) {
    return service.dispatch(
        new AgentService.AgentRequest(
            repoId,
            "ticket/" + workId,
            workId,
            workId,
            workId,
            null,
            admin,
            null,
            instruction,
            new EntityFacts("A title", "REFINED", false)));
  }

  private AgentWorktree row(String agentId) {
    return QuarkusTransaction.requiringNew().call(() -> agents.findById(UUID.fromString(agentId)));
  }

  private Workspace workspace(Long id) {
    return QuarkusTransaction.requiringNew().call(() -> workspaces.findById(id));
  }

  @Test
  void aRegularAgentQueuesWhileALeaseWaitsAndARepressAnswersIt() {
    AgentService.Dispatch first = dispatch("w-queued", false, "go");

    assertTrue(first.fresh());
    assertEquals(AgentService.AgentLaunch.QUEUED, first.agentLaunch());
    assertNull(first.agent().workspaceRowId(), "a lease waits already: no new workspace");
    assertEquals(AgentRunState.QUEUED, first.agent().runState());
    assertEquals(AgentSlot.QUEUED, first.agent().slot(), "no workspace yet (qits-2573)");
    assertEquals(
        List.of("refs/heads/ticket/w-queued", "refs/heads/ticket/w-queued-*"),
        GitRefs.read(row(first.agent().agentId()).gitRefs));

    AgentService.Dispatch again = dispatch("w-queued", false, "go");
    assertFalse(again.fresh());
    assertEquals(first.agent().agentId(), again.agent().agentId());
  }

  @Test
  void aQueuedAgentReadsQueuedSinceItWasQueued() {
    // qits-2007: a lease waits already, so the regular agent queues with no slot.
    AgentService.Dispatch queued = dispatch("w-phase-queued", false, "go");
    AgentWorktree row = row(queued.agent().agentId());

    assertEquals(AgentRunState.QUEUED, row.runState);
    assertNotNull(row.queuedAt);
    assertEquals(row.createdAt, row.queuedAt, "queued from its creation");
    assertNull(row.placedAt);
    assertEquals(AgentPhase.QUEUED, queued.agent().phase());
    assertEquals(row.queuedAt, queued.agent().phaseSince());
    assertNull(queued.agent().phaseDetail(), "no slot, so no slot's reason (qits-2515)");
  }

  @Test
  void anAgentsPhaseTimesFollowItsPlacementStartStopAndRequeue() {
    // qits-2007: runState RUNNING is written at placement, before any container exists, and the
    // activity is null until the harness reports; the phase says which of the two it is.
    Instant dispatchedAt = Instant.now();
    AgentService.Dispatch dispatched = dispatch("w-phase", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();

    AgentWorktree placed = row(agentId);
    assertEquals(AgentRunState.RUNNING, placed.runState);
    assertNotNull(placed.placedAt, "placement records when");
    assertFalse(placed.placedAt.isBefore(dispatchedAt));
    assertNull(placed.startedAt, "not started yet");
    assertEquals(
        AgentPhase.PROVISIONING, service.get(id).phase(), "its slot's daemon has not connected");
    assertEquals(placed.placedAt, service.get(id).phaseSince());

    service.awaitSchedulerIdle();
    QuarkusTransaction.requiringNew()
        .run(() -> workspaces.findById(slot).runtimeStatus = WorkspaceRuntimeStatus.RUNNING);
    liveness.markLive(slot);
    try {
      // The listing the agent doors answer: placed, daemon there, harness not started.
      AgentDto starting =
          service.list("w-phase", null, AgentState.ACTIVE).stream()
              .filter(a -> a.agentId().equals(agentId))
              .findFirst()
              .orElseThrow();
      assertEquals(AgentRunState.RUNNING, starting.runState(), "runState keeps its meaning");
      assertNull(starting.activity(), "and so does activity");
      assertEquals(AgentPhase.STARTING, starting.phase());
      assertEquals(AgentSlot.HELD, starting.slot(), "its DIRECT workspace holds it (qits-2573)");
      assertEquals(placed.placedAt, starting.phaseSince());

      service.reconcile();
      assertTrue(service.isStarted(id));
      AgentWorktree started = row(agentId);
      assertNotNull(started.startedAt, "the start records when");
      assertEquals(placed.placedAt, started.placedAt, "a start does not move the placement");
      AgentDto ready = service.get(id);
      assertEquals(AgentPhase.READY, ready.phase());
      assertEquals(started.startedAt, ready.phaseSince());
      service.awaitSchedulerIdle();

      // A stop takes its harness: neither placed nor started, and no phase.
      AgentDto stopped = service.stop(id, "alice");
      assertNull(stopped.phase());
      assertNull(stopped.phaseSince());
      assertNull(row(agentId).placedAt);
      assertNull(row(agentId).startedAt);
      service.awaitSchedulerIdle();

      // Prompted, it resumes in its slot: placed and started again.
      Instant promptedAt = Instant.now();
      service.deliver(id, "carry on", false, "alice");
      service.reconcile();
      service.awaitSchedulerIdle();
      AgentWorktree resumed = row(agentId);
      assertEquals(AgentRunState.RUNNING, resumed.runState);
      assertNotNull(resumed.placedAt);
      assertFalse(resumed.placedAt.isBefore(promptedAt), "placed again by the resume");
      assertNotNull(resumed.startedAt);
      assertFalse(resumed.startedAt.isBefore(promptedAt), "started again");
      assertEquals(AgentPhase.READY, service.get(id).phase());

      // Its slot goes: requeued, so neither placed nor started there any more.
      Instant goneAt = Instant.now();
      QuarkusTransaction.requiringNew()
          .run(() -> workspaces.findById(slot).status = WorkspaceStatus.ABANDONED);
      service.reconcile();
      AgentWorktree requeued = row(agentId);
      assertNotEquals(slot, requeued.workspaceId, "taken out of the slot that is gone");
      assertNull(requeued.startedAt);
      assertNotNull(requeued.queuedAt);
      assertFalse(requeued.queuedAt.isBefore(goneAt), "queued from the requeue");
      if (requeued.runState == AgentRunState.QUEUED) {
        assertNull(requeued.placedAt);
        AgentDto queued = service.get(id);
        assertEquals(AgentPhase.QUEUED, queued.phase());
        assertEquals(requeued.queuedAt, queued.phaseSince());
      } else {
        // A pass kicked meanwhile placed it in a new slot already: placed after the requeue.
        assertFalse(requeued.placedAt.isBefore(requeued.queuedAt));
      }
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void anAgentNeedsAWorkItemAndABranchOtherThanTheDefault() {
    assertThrows(BadRequestException.class, () -> dispatch(" ", false, null));
    assertThrows(
        BadRequestException.class,
        () ->
            service.dispatch(
                new AgentService.AgentRequest(
                    repoId, "main", "w-main", null, null, null, false, null, null, null)));
  }

  @Test
  void anAdminAgentGetsAnAdminSlotAndIsStartedWithItsCredentialOnceTheDaemonAnswers() {
    AgentService.Dispatch dispatched = dispatch("w-admin", true, "first turn");
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();

    assertNotNull(slot, "an admin agent always gets a DIRECT slot");
    assertEquals(AgentService.AgentLaunch.SCHEDULED, dispatched.agentLaunch());
    Workspace ws = workspace(slot);
    assertTrue(ws.admin);
    assertEquals(WorkspacePlacement.DIRECT, ws.placement);
    assertNull(ws.branch, "a slot names no branch");
    assertNotNull(dispatched.agentIdentity(), "the agent holds a token of its own");
    assertEquals(1, commissioner.agentTokensMinted().size());
    assertEquals(
        agentId,
        commissioner.agentTokensMinted().get(0).agentId(),
        "the agent claim (qits-1213) is minted from the agent's own id");
    assertEquals(
        List.of("refs/heads/ticket/w-admin", "refs/heads/ticket/w-admin-*"),
        commissioner.agentTokensMinted().get(0).gitRefs());

    liveness.markLive(slot);
    service.reconcile();

    AgentDaemon.Start start =
        daemon.starts().stream().filter(s -> s.agentId().equals(agentId)).findFirst().orElseThrow();
    assertEquals("first turn", start.instruction());
    assertEquals("ticket/w-admin", start.wrapperBranch());
    assertEquals(row(agentId).commissionedToken, start.env().get("QITS_TOKEN"));
    AgentWorktree after = row(agentId);
    assertNull(after.pendingText, "the instruction was handed over");
    assertEquals("session-" + agentId, after.sessionId);
    assertTrue(service.isStarted(UUID.fromString(agentId)));

    // A daemon restart: the agent is started again, resuming its session.
    service.onDaemonConnection(slot);
    service.reconcile();
    assertEquals("session-" + agentId, daemon.starts().get(daemon.starts().size() - 1).sessionId());
    liveness.markDead(slot);
  }

  @Test
  void aStartCarriesTheAgentsOwnCommitIdentity() {
    // qits-1666: author and committer name the agent, not the platform, under qits.<domain>.
    AgentService.Dispatch dispatched = dispatch("w-identity", true, "go");
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);

    service.reconcile();

    AgentDaemon.Start start =
        daemon.starts().stream().filter(s -> s.agentId().equals(agentId)).findFirst().orElseThrow();
    assertEquals("agent-" + agentId, start.env().get("GIT_AUTHOR_NAME"));
    assertEquals("agent-" + agentId + "@qits.example.test", start.env().get("GIT_AUTHOR_EMAIL"));
    assertEquals("agent-" + agentId, start.env().get("GIT_COMMITTER_NAME"));
    assertEquals("agent-" + agentId + "@qits.example.test", start.env().get("GIT_COMMITTER_EMAIL"));
    liveness.markDead(slot);
  }

  @Test
  void aStartCarriesNoAgentConfigWhenEitherPropertyIsBlank() {
    // qits-1382: this class's profile ships both qits.workspace.agent-config.* blank, the shipped
    // default; AgentConfigStartTest is the pair-set half, on the shared profile that pins them.
    AgentService.Dispatch dispatched = dispatch("w-no-agent-config", true, "go");
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);

    service.reconcile();

    AgentDaemon.Start start =
        daemon.starts().stream().filter(s -> s.agentId().equals(agentId)).findFirst().orElseThrow();
    assertNull(start.agentConfig());
    liveness.markDead(slot);
  }

  @Test
  void aDeliveryReachesARunningAgentAtItsNextTurn() {
    AgentService.Dispatch dispatched = dispatch("w-turn", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();

    AgentService.Delivery delivery = service.deliver("w-turn", "next phase", false);
    assertEquals(agentId, delivery.agentId());
    assertTrue(delivery.delivered());
    assertEquals(
        "Queued: said at once if the agent is idle, else when its current turn ends, and after"
            + " 15 minutes regardless.",
        delivery.detail());
    service.reconcile();

    assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " next phase"));
    assertNull(row(agentId).pendingText);
    liveness.markDead(slot);
  }

  @Test
  void anIdleAgentWhoseBackgroundWorkIsInFlightIsShownBusy() {
    // qits-1601: the turn ended (Stop, then idle_prompt) while the agent's own subagent still ran;
    // the door said IDLE/WAITING and the delivery desk prompted a working agent as stalled.
    AgentService.Dispatch dispatched = dispatch("w-background-shown", true, null);
    String agentId = dispatched.agent().agentId();
    try {
      activityView.reportWithBackgroundWork(agentId, AgentActivityState.IDLE);
      assertEquals(AgentActivityState.BUSY, service.get(UUID.fromString(agentId)).activity());

      activityView.reportWithBackgroundWork(agentId, AgentActivityState.WAITING);
      assertEquals(AgentActivityState.BUSY, service.get(UUID.fromString(agentId)).activity());

      activityView.report(agentId, AgentActivityState.WAITING);
      assertEquals(
          AgentActivityState.WAITING,
          service.get(UUID.fromString(agentId)).activity(),
          "with nothing in flight, the raw state");
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void aTurnIsTypedAtOnceIntoAnIdleAgentShownBusyByItsBackgroundWork() {
    // qits-1601: the shown BUSY is for readers only. The drive gate reads the raw state, so a turn
    // boundary is still one and a pending turn is said at once — not held for the turn window.
    AgentService.Dispatch dispatched = dispatch("w-background-drive", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      String said = "turn " + slot + " " + agentId + " the answer";

      // The control: a raw BUSY holds the turn back for the window.
      activityView.report(agentId, AgentActivityState.BUSY);
      service.deliver("w-background-drive", "the answer", false);
      service.reconcile();
      assertFalse(daemon.callsFor(agentId).contains(said), "held while the harness is mid turn");

      activityView.reportWithBackgroundWork(agentId, AgentActivityState.IDLE);
      assertEquals(AgentActivityState.BUSY, service.get(UUID.fromString(agentId)).activity());
      service.reconcile();

      assertTrue(daemon.callsFor(agentId).contains(said), daemon.callsFor(agentId).toString());
      assertNull(row(agentId).pendingText);
    } finally {
      activityView.forget(agentId);
      liveness.markDead(slot);
    }
  }

  @Test
  void aDeliveryReachesAnAgentWhoseBranchAReleaseConsumedMidItem() {
    // qits-248: a release took the agent's wrapper branch mid-item, and the next phase's turn was
    // answered "nobody works on it" while the agent still ran. Since qits-1605 the agent of an open
    // item is not even OBSOLETE.
    AgentService.Dispatch dispatched = dispatch("w-obsolete", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    releaseWrapperMidItem(agentId);

    AgentService.Delivery delivery = service.deliver("w-obsolete", "verify it", false);
    assertEquals(agentId, delivery.agentId());
    assertTrue(delivery.delivered());
    service.reconcile();

    assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " verify it"));
    liveness.markDead(slot);
  }

  /**
   * The agent's item is VERIFIED and a release takes its wrapper branch: the agent is OBSOLETE at
   * once (D4, qits-1605). Its last activity is set to now first, so the pass the release kicks
   * cannot sweep it from under the test (its item is closed now); a test that wants it idle
   * backdates it after. The status is written on the row alone, as the entity door would: a test
   * that reopens the item says so itself.
   */
  private void releaseWrapperOf(String agentId) {
    service.awaitSchedulerIdle();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree agent = agents.findById(UUID.fromString(agentId));
              agent.entityStatus = "VERIFIED";
              agent.lastActivityAt = Instant.now();
            });
    AgentWorktree agent = row(agentId);
    AgentService.Resolution resolution =
        service.resolveReleasedBranch(
            agent.repositoryId, agent.wrapperBranch, "2026.1.1", "abc", null);
    assertTrue(resolution.agentIds().contains(agentId), resolution.toString());
    assertEquals(AgentState.OBSOLETE, row(agentId).state);
  }

  /**
   * A release takes the wrapper branch of the agent's open item: it stays ACTIVE, the release
   * recorded on it (qits-1605).
   */
  private AgentService.Resolution releaseWrapperMidItem(String agentId) {
    AgentWorktree agent = row(agentId);
    assertFalse(
        Set.of("VERIFIED", "DONE", "DROPPED").contains(String.valueOf(agent.entityStatus)),
        "the item is open: " + agent.entityStatus);
    AgentService.Resolution resolution =
        service.resolveReleasedBranch(
            agent.repositoryId, agent.wrapperBranch, "2026.1.1", "abc", null);
    assertTrue(resolution.resolved(), "an ACTIVE agent owned the branch");
    assertEquals(List.of(), resolution.agentIds(), "nobody is made OBSOLETE");
    AgentWorktree after = row(agentId);
    assertEquals(AgentState.ACTIVE, after.state);
    assertNotNull(after.branchConsumedAt);
    assertEquals("2026.1.1", after.consumedVersion);
    assertEquals("abc", after.consumedCommit);
    return resolution;
  }

  private long liveRowsOf(String workId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                agents.findByWorkIds(List.of(workId)).stream()
                    .filter(a -> a.state != AgentState.REMOVED)
                    .count());
  }

  @Test
  void aDispatchRevivesTheAgentAReleaseMadeObsoleteInsteadOfMakingASecond() {
    // qits-1199: a release took the agent's wrapper branch mid-item, the next dispatch made a
    // second agent on the same wrapper branch, and its daemon refused it "already checked out".
    // Since qits-1605 a release mid-item leaves the agent ACTIVE; an OBSOLETE agent on the branch
    // is one whose item closed and was reopened, and the same rule holds for it.
    AgentService.Dispatch first = dispatch("w-revive", true, "first phase");
    String agentId = first.agent().agentId();
    Long slot = first.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    releaseWrapperOf(agentId);
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(UUID.fromString(agentId)).cleanupPromptedAt = Instant.now());

    // The item is reopened and dispatched again.
    AgentService.Dispatch again = dispatch("w-revive", true, "next phase");

    assertEquals(agentId, again.agent().agentId(), "the item's agent is the answer");
    assertFalse(again.fresh());
    assertEquals(AgentState.ACTIVE, again.agent().state());
    AgentWorktree revived = row(agentId);
    assertEquals(AgentState.ACTIVE, revived.state);
    assertNull(revived.obsoleteAt);
    assertNull(revived.cleanupPromptedAt);
    assertNull(revived.branchConsumedAt, "the release's mark goes with the revive (qits-1605)");
    assertNull(revived.consumedVersion);
    assertNull(revived.consumedCommit);
    assertEquals(slot, revived.workspaceId, "it keeps its slot, worktree and session");
    assertEquals(1, liveRowsOf("w-revive"), "no second agent for the item");
    liveness.markDead(slot);
  }

  @Test
  void aRevivedAgentHearsTheNewInstructionRunningOrYielded() {
    AgentService.Dispatch running = dispatch("w-revive-running", true, null);
    String runningId = running.agent().agentId();
    Long runningSlot = running.agent().workspaceRowId();
    AgentService.Dispatch yielded = dispatch("w-revive-yielded", true, null);
    String yieldedId = yielded.agent().agentId();
    Long yieldedSlot = yielded.agent().workspaceRowId();
    liveness.markLive(runningSlot);
    liveness.markLive(yieldedSlot);
    service.reconcile();
    assertTrue(service.isStarted(UUID.fromString(runningId)));
    releaseWrapperOf(runningId);
    releaseWrapperOf(yieldedId);
    setRunState(yieldedId, AgentRunState.YIELDED);

    AgentService.Dispatch toRunning = dispatch("w-revive-running", true, "verify the fix");
    AgentService.Dispatch toYielded = dispatch("w-revive-yielded", true, "verify it too");
    assertEquals(AgentService.AgentLaunch.SCHEDULED, toRunning.agentLaunch(), "not skipped");
    service.reconcile();

    assertTrue(
        daemon.callsFor(runningId)
            .contains("turn " + runningSlot + " " + runningId + " verify the fix"));
    assertEquals(AgentRunState.RUNNING, row(yieldedId).runState, "the yielded agent resumed");
    assertTrue(
        daemon.callsFor(yieldedId)
            .contains("turn " + yieldedSlot + " " + yieldedId + " verify it too"));
    assertEquals(yieldedId, toYielded.agent().agentId());
    liveness.markDead(runningSlot);
    liveness.markDead(yieldedSlot);
  }

  @Test
  void anObsoleteAgentOnAnotherWrapperBranchGetsANewAgentBesideIt() {
    AgentService.Dispatch first = dispatch("w-other-branch", true, null);
    String agentId = first.agent().agentId();
    releaseWrapperOf(agentId);

    AgentService.Dispatch other =
        service.dispatch(
            new AgentService.AgentRequest(
                repoId,
                "epic/w-other-branch",
                "w-other-branch",
                "w-other-branch",
                null,
                "w-other-branch",
                true,
                null,
                "go",
                new EntityFacts("A title", "REFINED", false)));

    assertTrue(other.fresh());
    assertNotEquals(agentId, other.agent().agentId());
    assertEquals(AgentState.OBSOLETE, row(agentId).state, "the old one is left as it was");
  }

  @Test
  void aDeliveryForAnItemNobodyWorksOnSaysSoAndCreatesNothing() {
    AgentService.Delivery delivery = service.deliver("w-nobody", "hello", false);
    assertNull(delivery.agentId());
    assertFalse(delivery.delivered() || delivery.launched() || delivery.resumed());
  }

  // --- a person's controls (epic qits-1667) -------------------------------------------------------

  @Test
  void aDeliveryByAgentIdReachesTheAgentAndTheWorkIdFormIsTheSameCall() {
    AgentService.Dispatch dispatched = dispatch("w-by-id", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();

      AgentService.Delivery byId = service.deliver(id, "by id", false, "alice");
      assertEquals(agentId, byId.agentId());
      assertTrue(byId.delivered());
      service.reconcile();
      assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " by id"));

      AgentService.Delivery byWork = service.deliver("w-by-id", "by work", false);
      assertEquals(byId.detail(), byWork.detail(), "the work-item form delegates");
      service.reconcile();
      assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " by work"));

      assertThrows(BadRequestException.class, () -> service.deliver(id, " ", false));
      assertThrows(
          eu.wohlben.qits.workspaces.error.NotFoundException.class, () -> service.deliver(UUID.randomUUID(), "anyone?", false));
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aRemovedAgentHearsNothing() {
    UUID id = agentIn(runnerSlot(), false, AgentRunState.RUNNING);
    service.markRemoved(id, AgentRemoved.DISCARDED, false, "gone");

    ConflictException refused =
        assertThrows(ConflictException.class, () -> service.deliver(id, "hello?", false, "alice"));
    assertEquals("AGENT_REMOVED", refused.code());
    assertNull(row(id.toString()).pendingText, "nothing was said");
    assertThrows(ConflictException.class, () -> service.stop(id, "alice"));
    assertThrows(ConflictException.class, () -> service.restart(id, "alice"));
    assertThrows(ConflictException.class, () -> service.yieldSlot(id, "alice"));
    assertThrows(ConflictException.class, () -> service.interrupt(id, "alice"));
  }

  @Test
  void aStoppedAgentIsLeftAloneByTheSchedulerAndAPromptStartsItAgain() {
    AgentService.Dispatch dispatched = dispatch("w-stop", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      assertTrue(service.isStarted(id));
      service.awaitSchedulerIdle();

      AgentDto stopped = service.stop(id, "alice");
      assertEquals(AgentRunState.STOPPED, stopped.runState());
      assertEquals(slot, stopped.workspaceRowId(), "it keeps its workspace");
      assertTrue(
          daemon.callsFor(agentId).contains("yield " + slot + " " + agentId),
          "its harness is stopped on the daemon");
      assertFalse(service.isStarted(id));
      service.awaitSchedulerIdle();

      // Stopped again: a no-op, and no second daemon call.
      List<String> before = daemon.callsFor(agentId);
      assertEquals(AgentRunState.STOPPED, service.stop(id, "alice").runState());
      assertEquals(before, daemon.callsFor(agentId));

      // Never nudged, however long it has been quiet, on an item mid-phase.
      QuarkusTransaction.requiringNew()
          .run(() -> agents.findById(id).entityStatus = "IMPLEMENTING");
      backdateQuiet(agentId, Duration.ofHours(5));
      service.nudgeIdle(Duration.ofMinutes(1), 3);
      assertNull(row(agentId).pendingText, "a stopped agent is not nudged");

      // A wait that fires for it is marked fired, and its turn waits on the row.
      waits.create(id, "ci run 1667", EventSelection.of("BuildStatusChanged"), null);
      assertEquals(1, waits.onEvent("ev-stopped", "BuildStatusChanged", Instant.now(), "{}"));
      String wake = row(agentId).pendingText;
      assertNotNull(wake, "the wake is appended to the pending turn");
      long starts = startsOf(agentId);
      service.reconcile();
      assertEquals(AgentRunState.STOPPED, row(agentId).runState, "not resumed by the wake");
      assertEquals(starts, startsOf(agentId), "not started");
      assertFalse(
          daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("turn ")
              && c.contains("ci run 1667")),
          "not driven");
      assertEquals(wake, row(agentId).pendingText);

      // Prompted, it goes back to the scheduler and starts again, its session resumed.
      AgentService.Delivery delivery = service.deliver(id, "carry on", false, "alice");
      assertEquals("The agent was stopped; it starts again with this turn.", delivery.detail());
      assertTrue(delivery.resumed(), "handed back as a yielded agent with a turn to hear");
      service.reconcile();
      service.awaitSchedulerIdle();
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);
      AgentDaemon.Start again = lastStartOf(agentId);
      assertEquals("session-" + agentId, again.sessionId(), "its session is resumed");
      assertTrue(again.instruction().contains("carry on"), again.instruction());
      assertTrue(again.instruction().contains("ci run 1667"), "the wake is heard now");
    } finally {
      liveness.markDead(slot);
    }
  }

  /**
   * qits-1970: the machine delivery door — qits-projects relays every thread comment, phase advance
   * and hand-on through it — never starts a STOPPED agent, by work item or by id. The turn waits on
   * the row; a person's prompt still starts it, and it hears both.
   */
  @Test
  void aMachineDeliveryLeavesAStoppedAgentStoppedAndAPromptStillStartsIt() {
    AgentService.Dispatch dispatched = dispatch("w-stop-relay", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      service.awaitSchedulerIdle();
      service.stop(id, "alice");
      service.awaitSchedulerIdle();
      long starts = startsOf(agentId);

      AgentService.Delivery relayed = service.deliver("w-stop-relay", "why", false);
      assertEquals(agentId, relayed.agentId());
      assertTrue(relayed.delivered(), "the turn is kept");
      assertFalse(relayed.launched());
      assertFalse(relayed.resumed());
      assertTrue(relayed.detail().contains("STOPPED"), relayed.detail());
      service.reconcile();
      service.awaitSchedulerIdle();
      assertEquals(AgentRunState.STOPPED, row(agentId).runState, "still stopped");
      assertEquals("why", row(agentId).pendingText, "the turn waits on the row");
      assertEquals(starts, startsOf(agentId), "not started");
      assertFalse(service.isStarted(id));

      // The UUID form with no caller is the machine door too.
      AgentService.Delivery byId = service.deliver(id, "and this", false);
      assertTrue(byId.delivered());
      assertFalse(byId.launched() || byId.resumed());
      service.reconcile();
      service.awaitSchedulerIdle();
      assertEquals(AgentRunState.STOPPED, row(agentId).runState);
      assertEquals("why\n\nand this", row(agentId).pendingText);
      assertEquals(starts, startsOf(agentId));

      // A person's prompt starts it again, and it hears what waited.
      AgentService.Delivery prompted = service.deliver(id, "carry on", false, "alice");
      assertTrue(prompted.resumed(), "handed back as a yielded agent with a turn to hear");
      service.reconcile();
      service.awaitSchedulerIdle();
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);
      String heard = lastStartOf(agentId).instruction();
      assertTrue(heard.contains("why") && heard.contains("carry on"), heard);
    } finally {
      liveness.markDead(slot);
    }
  }

  /**
   * qits-1970: a stop that lands while the daemon launches the agent wins. The start blocks in the
   * daemon for as long as a real launch takes; the stop's daemon yield finds nothing yet, so the
   * start, once answered, must neither record nor announce the agent as started, and stops the
   * harness it just launched.
   */
  @Test
  void aStopDuringALaunchIsNotUndoneByTheLaunchsAnswer() throws Exception {
    AgentService.Dispatch dispatched = dispatch("w-stop-launch", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    service.awaitSchedulerIdle();
    FakeAgentDaemon.Hold hold = daemon.holdNextStart(agentId);
    liveness.markLive(slot);
    ExecutorService pass = Executors.newSingleThreadExecutor();
    try {
      Future<?> reconciled = pass.submit(() -> service.reconcile());
      assertTrue(hold.entered().await(30, TimeUnit.SECONDS), "the start is in the daemon");

      assertEquals(AgentRunState.STOPPED, service.stop(id, "alice").runState());
      hold.release().countDown();
      reconciled.get(60, TimeUnit.SECONDS);
      service.awaitSchedulerIdle();

      assertEquals(AgentRunState.STOPPED, row(agentId).runState);
      assertFalse(service.isStarted(id), "not recorded as started");
      List<String> calls = daemon.callsFor(agentId);
      int lastStart = -1;
      for (int i = 0; i < calls.size(); i++) {
        if (calls.get(i).startsWith("start ")) {
          lastStart = i;
        }
      }
      assertTrue(lastStart >= 0, calls.toString());
      assertEquals(
          "yield " + slot + " " + agentId,
          calls.get(calls.size() - 1),
          "the launched harness is stopped again: " + calls);
      assertTrue(
          calls.subList(lastStart + 1, calls.size()).stream().allMatch(c -> c.startsWith("yield ")),
          calls.toString());
      assertTrue(
          announced.of(AgentStarted.class, e -> e.agentId().equals(agentId)).isEmpty(),
          "never announced as started");
    } finally {
      hold.release().countDown();
      pass.shutdownNow();
      liveness.markDead(slot);
    }
  }

  /**
   * qits-1973: a dispatch of a STOPPED agent's item starts it again, as a person's prompt does — the
   * machine door's turn that waited on the row is kept and the instruction appended after it, not
   * dropped because something waited. It goes back to the scheduler as YIELDED, and the resume makes
   * it RUNNING, announced once.
   */
  @Test
  void aDispatchOfAStoppedAgentsItemStartsItAgainWithEveryWaitingTurn() {
    AgentService.Dispatch dispatched = dispatch("w-stop-dispatch", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      service.awaitSchedulerIdle();
      service.stop(id, "person");
      service.awaitSchedulerIdle();
      service.deliver("w-stop-dispatch", "comment", false);
      service.awaitSchedulerIdle();
      assertEquals(AgentRunState.STOPPED, row(agentId).runState, "the machine door leaves it");
      assertEquals("comment", row(agentId).pendingText);
      long starts = startsOf(agentId);

      AgentService.Dispatch again = dispatch("w-stop-dispatch", true, "phase");
      assertFalse(again.fresh());
      assertEquals(agentId, again.agent().agentId());
      assertEquals(AgentService.AgentLaunch.SCHEDULED, again.agentLaunch());
      assertEquals(AgentRunState.YIELDED, again.agent().runState(), "back to the scheduler");

      service.reconcile();
      service.awaitSchedulerIdle();
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);
      assertEquals(starts + 1, startsOf(agentId), "its harness is started again");
      String heard = lastStartOf(agentId).instruction();
      assertTrue(heard.contains("comment") && heard.contains("phase"), heard);
      assertEquals(
          1,
          announced.of(AgentResumed.class, e -> e.agentId().equals(agentId)).size(),
          "resumed once");
      assertEquals(
          AgentResumed.TURN_PENDING,
          announced.of(AgentResumed.class, e -> e.agentId().equals(agentId)).get(0).reason());
    } finally {
      liveness.markDead(slot);
    }
  }

  /**
   * qits-1973: an agent stopped before it had a workspace is queued again by a dispatch of its item,
   * holding both turns, and is offered a slot as a fresh agent is — here none is free.
   */
  @Test
  void aDispatchOfAnAgentStoppedWhileQueuedQueuesItAgain() {
    AgentService.Dispatch dispatched = dispatch("w-stop-queued", false, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    assertEquals(AgentRunState.QUEUED, dispatched.agent().runState());
    service.stop(id, "person");
    service.awaitSchedulerIdle();
    assertEquals(AgentRunState.STOPPED, row(agentId).runState);

    AgentService.Dispatch again = dispatch("w-stop-queued", false, "phase");
    assertFalse(again.fresh());
    assertEquals(AgentService.AgentLaunch.QUEUED, again.agentLaunch());
    assertEquals(AgentRunState.QUEUED, again.agent().runState());
    service.awaitSchedulerIdle();
    AgentWorktree queued = row(agentId);
    assertEquals(AgentRunState.QUEUED, queued.runState, "a lease waits already: no slot");
    assertNull(queued.workspaceId);
    assertEquals("go\n\nphase", queued.pendingText);
  }

  @Test
  void aStoppedAgentFreesItsSlotForAQueuedOne() {
    service.awaitSchedulerIdle();
    Long slot = runnerSlot();
    UUID stopped = agentIn(slot, false, AgentRunState.RUNNING);
    service.stop(stopped, "alice");
    service.awaitSchedulerIdle();
    UUID queued = agentIn(null, false, AgentRunState.QUEUED);

    service.placeQueued();

    AgentWorktree placed = row(queued.toString());
    assertEquals(AgentRunState.RUNNING, placed.runState);
    assertEquals(slot, placed.workspaceId, "the stopped agent holds no slot");
    assertEquals(AgentRunState.STOPPED, row(stopped.toString()).runState);
  }

  /**
   * qits-3174: a person's stop left the slot's container and WORKSPACE lease running, so the agent
   * read HELD and the desk counted it running (Slots 3 of 3 with two agents at work). After the
   * grace the pass stops the slot and ends its lease; a restart brings it up again.
   */
  @Test
  void aSlotWhoseAgentsAreAllStoppedGivesItsLeaseBackAfterTheGrace() {
    service.awaitSchedulerIdle();
    targets.endsAtOnce();
    Long slot = leasedTargetSlot();
    UUID leaseId = workspace(slot).leaseId;
    UUID id = agentIn(slot, false, AgentRunState.RUNNING);
    String agentId = id.toString();
    service.stop(id, "alice");
    service.awaitSchedulerIdle();
    assertEquals(AgentSlot.HELD, service.get(id).slot(), "stopped, and its slot still leased");

    Instant now = Instant.now();
    service.releaseStoppedSlots(now);
    service.releaseStoppedSlots(now.plusSeconds(60));
    assertEquals(leaseId, workspace(slot).leaseId, "inside the grace the lease is kept");
    assertEquals(WorkspaceRuntimeStatus.RUNNING, workspace(slot).runtimeStatus);

    service.releaseStoppedSlots(now.plus(Duration.ofMinutes(3)));

    Workspace released = workspace(slot);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, released.runtimeStatus);
    assertNull(released.leaseId, "its lease ended");
    assertEquals(WorkspaceStatus.ACTIVE, released.status, "a pause: the slot and its volume stay");
    assertTrue(
        targets.endReasons(leaseId).stream()
            .anyMatch(r -> r.endsWith("stop-container by " + AgentService.PROVISION_FAILURES_BY)),
        String.valueOf(targets.endReasons(leaseId)));
    AgentDto stopped = service.get(id);
    assertEquals(AgentRunState.STOPPED, stopped.runState(), "the agent itself stays stopped");
    assertEquals(AgentSlot.NONE, stopped.slot(), "and no longer counts as running");
    List<WorkspaceStopped> announcedStops =
        announced.of(WorkspaceStopped.class, e -> e.workspaceId().equals(slot.toString()));
    assertEquals(1, announcedStops.size());
    assertEquals(AgentService.PROVISION_FAILURES_BY, announcedStops.get(0).stoppedBy());
    assertEquals(List.of(agentId), announcedStops.get(0).affectedAgentIds());

    // Nothing more to give back.
    service.releaseStoppedSlots(now.plus(Duration.ofMinutes(10)));
    assertEquals(1, targets.endReasons(leaseId).size(), "ended once");

    // A restart brings the slot up again: a new lease is asked for.
    assertEquals(AgentRunState.YIELDED, service.restart(id, "alice").runState());
    service.awaitSchedulerIdle();
    service.awaitSlotStartsIdle();
    Workspace again = workspace(slot);
    assertNotEquals(WorkspaceRuntimeStatus.STOPPED, again.runtimeStatus, "started again");
    assertNotNull(again.leaseId);
    assertNotEquals(leaseId, again.leaseId);
  }

  @Test
  void aSlotThatAlsoHostsAnAgentThatIsNotStoppedKeepsItsLease() {
    service.awaitSchedulerIdle();
    targets.endsAtOnce();
    Long slot = leasedTargetSlot();
    UUID leaseId = workspace(slot).leaseId;
    UUID stopped = agentIn(slot, false, AgentRunState.RUNNING);
    agentIn(slot, false, AgentRunState.YIELDED);
    service.stop(stopped, "alice");
    service.awaitSchedulerIdle();

    Instant now = Instant.now();
    service.releaseStoppedSlots(now);
    service.releaseStoppedSlots(now.plus(Duration.ofMinutes(10)));

    assertEquals(leaseId, workspace(slot).leaseId, "the yielded agent still holds the slot");
    assertEquals(WorkspaceRuntimeStatus.RUNNING, workspace(slot).runtimeStatus);
    assertTrue(targets.endReasons(leaseId).isEmpty());
  }

  @Test
  void anAgentRestartedInsideTheGraceKeepsItsSlotAndTheGraceStartsAgain() {
    service.awaitSchedulerIdle();
    targets.endsAtOnce();
    Long slot = leasedTargetSlot();
    UUID leaseId = workspace(slot).leaseId;
    UUID id = agentIn(slot, false, AgentRunState.RUNNING);
    service.stop(id, "alice");
    service.awaitSchedulerIdle();
    Instant now = Instant.now();
    service.releaseStoppedSlots(now);

    service.restart(id, "alice");
    service.awaitSchedulerIdle();
    service.releaseStoppedSlots(now.plus(Duration.ofMinutes(3)));
    service.stop(id, "alice");
    service.awaitSchedulerIdle();
    service.releaseStoppedSlots(now.plus(Duration.ofMinutes(4)));

    assertEquals(leaseId, workspace(slot).leaseId, "stopped again one minute ago: inside its grace");
    assertTrue(targets.endReasons(leaseId).isEmpty());
  }

  /** A RUNNING TARGET slot of this test's wrapper holding a RUNNING lease qits-system knows. */
  private Long leasedTargetSlot() {
    UUID leaseId = UUID.randomUUID();
    UUID targetId = UUID.randomUUID();
    Long slot =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  Workspace row = new Workspace();
                  row.repositoryId = repoId;
                  row.workspaceId = "ws-" + UUID.randomUUID().toString().substring(0, 8);
                  row.status = WorkspaceStatus.ACTIVE;
                  row.runtimeStatus = WorkspaceRuntimeStatus.RUNNING;
                  row.placement = WorkspacePlacement.TARGET;
                  row.leaseId = leaseId;
                  row.targetId = targetId;
                  workspaces.persist(row);
                  return row.id;
                });
    targets.seed(
        new TargetPlacement.Lease(
            leaseId,
            slot.toString(),
            TargetPlacement.LeaseState.RUNNING,
            targetId,
            null,
            null,
            null,
            null,
            Instant.now()));
    return slot;
  }

  @Test
  void aQueuedAgentStoppedGivesUpItsPlaceAndARestartQueuesItAgain() {
    service.awaitSchedulerIdle();
    UUID id = agentIn(null, false, AgentRunState.QUEUED);

    ConflictException notStarted =
        assertThrows(ConflictException.class, () -> service.restart(id, "alice"));
    assertEquals("AGENT_NOT_STARTED", notStarted.code());

    assertEquals(AgentRunState.STOPPED, service.stop(id, "alice").runState());
    assertNull(row(id.toString()).workspaceId);
    assertTrue(daemon.callsFor(id.toString()).isEmpty(), "nothing ran, so nothing was stopped");
    service.awaitSchedulerIdle();
    service.placeQueued();
    assertEquals(AgentRunState.STOPPED, row(id.toString()).runState, "not placed");

    assertEquals(AgentRunState.QUEUED, service.restart(id, "alice").runState());
  }

  @Test
  void aStopWithNoDaemonAnsweringStillStops() {
    AgentService.Dispatch dispatched = dispatch("w-stop-unreachable", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      daemon.disconnect(slot);
      assertEquals(AgentRunState.STOPPED, service.stop(id, "alice").runState());
      assertEquals(AgentRunState.STOPPED, row(agentId).runState);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aRestartOfARunningAgentStartsItsHarnessAgainOnItsSession() {
    AgentService.Dispatch dispatched = dispatch("w-restart", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      long starts = startsOf(agentId);

      AgentDto restarted = service.restart(id, "alice");
      assertEquals(AgentRunState.RUNNING, restarted.runState());
      assertTrue(daemon.callsFor(agentId).contains("yield " + slot + " " + agentId));
      service.reconcile();
      assertEquals(starts + 1, startsOf(agentId), "started again");
      assertEquals("session-" + agentId, lastStartOf(agentId).sessionId());

      // Stopped, a restart hands it back to the scheduler as YIELDED: started, not yet running.
      service.stop(id, "alice");
      assertEquals(AgentRunState.YIELDED, service.restart(id, "alice").runState());
      service.reconcile();
      assertEquals(starts + 2, startsOf(agentId), "its harness is started again");
      assertEquals(AgentRunState.YIELDED, row(agentId).runState, "nothing to hear, so not running");
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void onlyARunningAgentYieldsAndItsHarnessKeepsRunning() {
    AgentService.Dispatch dispatched = dispatch("w-yield-door", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      service.awaitSchedulerIdle();
      List<String> before = daemon.callsFor(agentId);

      assertEquals(AgentRunState.YIELDED, service.yieldSlot(id, "agent-self").runState());
      assertEquals(before, daemon.callsFor(agentId), "the scheduler's own yield: no daemon call");
      assertTrue(service.isStarted(id), "the harness keeps running");

      ConflictException again =
          assertThrows(ConflictException.class, () -> service.yieldSlot(id, "agent-self"));
      assertEquals("Only a running agent yields; this one is YIELDED.", again.getMessage());

      // Resumable: a turn brings it back.
      service.deliver(id, "your answer", false, "alice");
      service.reconcile();
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void anInterruptReachesARunningHarnessAndNeverChangesItsRunState() {
    AgentService.Dispatch dispatched = dispatch("w-interrupt", true, "go");
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      UUID yielded = agentIn(runnerSlot(), false, AgentRunState.YIELDED);
      ConflictException noSession =
          assertThrows(ConflictException.class, () -> service.interrupt(yielded, "alice"));
      assertEquals("The agent has no running session (runState YIELDED).", noSession.getMessage());

      service.reconcile();
      AgentService.Interrupt interrupted = service.interrupt(id, "alice");
      assertTrue(interrupted.interrupted());
      assertEquals(agentId, interrupted.agentId());
      assertTrue(daemon.callsFor(agentId).contains("interrupt " + slot + " " + agentId));
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);

      daemon.interruptsAnswer(
          new AgentDaemon.Interrupted(
              AgentDaemon.Outcome.REFUSED, "The harness has not started yet."));
      ConflictException refused =
          assertThrows(ConflictException.class, () -> service.interrupt(id, "alice"));
      assertEquals("The harness has not started yet.", refused.getMessage());

      daemon.interruptsAnswer(
          new AgentDaemon.Interrupted(AgentDaemon.Outcome.UNREACHABLE, "no answer"));
      eu.wohlben.qits.workspaces.error.DomainException down =
          assertThrows(
              eu.wohlben.qits.workspaces.error.DomainException.class,
              () -> service.interrupt(id, "alice"));
      assertEquals(503, down.statusCode());
    } finally {
      liveness.markDead(slot);
    }
  }

  /**
   * qits-1603, shape A: a scheduler transaction that changes other columns only — here the start
   * refusal, as {@code recordRefusal} writes it — read the row before a delivery committed its turn
   * and flushes after. With every column in every UPDATE it wrote the pending text back as it read
   * it (null) and the turn was gone; {@code @DynamicUpdate} writes only what it changed.
   */
  @Test
  void aDeliveryIsNotUndoneByASchedulerWriteThatReadTheRowFirst() throws Exception {
    AgentService.Dispatch queued = dispatch("w-lost-turn", false, null);
    service.awaitSchedulerIdle();
    UUID id = UUID.fromString(queued.agent().agentId());
    assertEquals(AgentRunState.QUEUED, row(id.toString()).runState);
    assertNull(row(id.toString()).pendingText);

    CountDownLatch read = new CountDownLatch(1);
    CountDownLatch delivered = new CountDownLatch(1);
    ExecutorService scheduler = Executors.newSingleThreadExecutor();
    try {
      Future<?> refusal =
          scheduler.submit(
              () ->
                  QuarkusTransaction.requiringNew()
                      .run(
                          () -> {
                            // recordRefusal's read: plain, no lock.
                            AgentWorktree row = agents.findById(id);
                            read.countDown();
                            await(delivered);
                            row.startRefusal = "refused";
                            row.startRefusedAt = Instant.now();
                          }));
      await(read);
      // Commits at once: the scheduler's transaction read the row but holds no lock on it.
      service.deliver("w-lost-turn", "carry on", false);
      delivered.countDown();
      refusal.get(30, TimeUnit.SECONDS);
    } finally {
      delivered.countDown();
      scheduler.shutdownNow();
    }
    service.awaitSchedulerIdle();

    AgentWorktree after = row(id.toString());
    assertEquals("carry on", after.pendingText, "the delivered turn survives the scheduler's write");
    assertEquals("refused", after.startRefusal, "and the scheduler's own write landed");
  }

  /**
   * qits-1603, shape B: an append beside a compare-and-clear. The clear is {@code drive}'s after a
   * typed turn — emulated here, transaction body for transaction body, because {@code drive} is
   * private and only reaches it after a started daemon took the turn. It holds the row's lock from
   * its read to its commit, so the delivery waits for it and then appends to what the clear left:
   * without the delivery's lock it read "first" beside the clear and wrote "first" back with its
   * own text, the already-said turn to be said twice.
   */
  @Test
  void aClearThatReadTheRowBeforeAnAppendLeavesTheAppendedText() throws Exception {
    AgentService.Dispatch queued = dispatch("w-cleared-turn", false, "first");
    service.awaitSchedulerIdle();
    UUID id = UUID.fromString(queued.agent().agentId());
    assertEquals("first", row(id.toString()).pendingText);

    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try {
      Future<?> clear =
          threads.submit(
              () ->
                  QuarkusTransaction.requiringNew()
                      .run(
                          () -> {
                            AgentWorktree row =
                                agents
                                    .findByIdOptional(id, LockModeType.PESSIMISTIC_WRITE)
                                    .orElseThrow();
                            locked.countDown();
                            await(release);
                            if (Objects.equals(row.pendingText, "first")) {
                              row.pendingText = null;
                            }
                            row.pendingCompact = false;
                            row.lastActivityAt = Instant.now();
                          }));
      await(locked);
      Future<AgentService.Delivery> delivery =
          threads.submit(() -> service.deliver("w-cleared-turn", "second", false));
      Thread.sleep(500);
      assertFalse(delivery.isDone(), "the delivery waits for the clear's lock");
      release.countDown();
      clear.get(30, TimeUnit.SECONDS);
      assertNotNull(delivery.get(30, TimeUnit.SECONDS).agentId());
    } finally {
      release.countDown();
      threads.shutdownNow();
    }
    service.awaitSchedulerIdle();

    assertEquals("second", row(id.toString()).pendingText, "said once, and the new turn kept");
  }

  /** A latch the other thread counts down, bounded: a deadlock fails the test, never hangs it. */
  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for the other transaction");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** A TARGET slot of this test's wrapper, made by hand: no lease runs it, so nothing starts. */
  private Long runnerSlot() {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Workspace row = new Workspace();
              row.repositoryId = repoId;
              row.workspaceId = "ws-" + UUID.randomUUID().toString().substring(0, 8);
              row.status = WorkspaceStatus.ACTIVE;
              row.runtimeStatus = WorkspaceRuntimeStatus.STOPPED;
              row.placement = WorkspacePlacement.TARGET;
              workspaces.persist(row);
              return row.id;
            });
  }

  /** An agent row of this test's wrapper, put straight into {@code slot} (null: queued). */
  private UUID agentIn(Long slot, boolean admin, AgentRunState runState) {
    return agentIn(slot, admin, runState, Instant.now());
  }

  private UUID agentIn(Long slot, boolean admin, AgentRunState runState, Instant createdAt) {
    UUID id = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = new AgentWorktree();
              row.id = id;
              row.repositoryId = repoId;
              row.workId = "w-" + id;
              row.wrapperBranch = "ticket/w-" + id;
              row.admin = admin;
              row.workspaceId = slot;
              row.runState = runState;
              row.createdAt = createdAt;
              row.gitRefs = "[]";
              agents.persist(row);
            });
    return id;
  }

  private void setRunState(String agentId, AgentRunState runState) {
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(UUID.fromString(agentId)).runState = runState);
  }

  /**
   * qits-2265, on a DIRECT admin slot: a stop-container yields its RUNNING agent and forgets it as
   * started, so the turn that wakes it starts the slot again; WorkspaceStopped names who and why.
   */
  @Test
  void stoppingTheContainerYieldsItsRunningAgentAndAWakeStartsTheSlotAgain() {
    AgentService.Dispatch dispatched = dispatch("w-stopped-slot", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    service.awaitSchedulerIdle();
    QuarkusTransaction.requiringNew()
        .run(() -> workspaces.findById(slot).runtimeStatus = WorkspaceRuntimeStatus.RUNNING);
    liveness.markLive(slot);
    try {
      service.reconcile();
      assertTrue(service.isStarted(id));

      workspaceService.stopContainer(slot, "alice");
      liveness.markDead(slot);
      service.onDaemonConnection(slot);
      service.awaitSchedulerIdle();

      assertEquals(WorkspaceRuntimeStatus.STOPPED, workspace(slot).runtimeStatus);
      assertEquals(AgentRunState.YIELDED, row(agentId).runState);
      assertFalse(service.isStarted(id), "its harness went with the container");
      assertEquals(1, announced.of(AgentYielded.class, e -> e.agentId().equals(agentId)).size());
      List<WorkspaceStopped> stopped =
          announced.of(WorkspaceStopped.class, e -> e.workspaceId().equals(slot.toString()));
      assertEquals(1, stopped.size());
      assertEquals("alice", stopped.get(0).stoppedBy());
      assertEquals("stop-container by alice", stopped.get(0).reason());
      assertEquals(List.of(agentId), stopped.get(0).affectedAgentIds());

      // Nothing to hear: the slot stays stopped. Then a wait's wake: the slot is started again.
      service.reconcile();
      service.awaitSlotStartsIdle();
      assertEquals(WorkspaceRuntimeStatus.STOPPED, workspace(slot).runtimeStatus);
      QuarkusTransaction.requiringNew()
          .run(() -> agents.findById(id).pendingText = "Your wait \"ci\" timed out.");
      service.reconcile();
      // The slot's start runs off the pass (qits-2265).
      service.awaitSlotStartsIdle();
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);
      assertNotEquals(
          WorkspaceRuntimeStatus.STOPPED, workspace(slot).runtimeStatus, "started for the turn");
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aYieldOnlyFreesTheSlotAndTheHarnessKeepsRunning() {
    AgentService.Dispatch first = dispatch("w-first", true, null);
    String firstId = first.agent().agentId();
    Long slot = first.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    assertTrue(service.isStarted(UUID.fromString(firstId)));
    // The scheduler coalesces a kick per dispatch/reconnect and runs it on its own thread; wait out
    // any still-pending pass from this or an earlier test before hand-queuing below, or a stray
    // placeQueued() could place that agent itself and starve this test's own yieldBlocked() call.
    service.awaitSchedulerIdle();

    // An admin agent always gets a new slot, so queue one by hand to stand for a full target.
    UUID queued = agentIn(null, true, AgentRunState.QUEUED);
    // The first agent has waited for input since long before the yield time, with no frame since.
    backdateQuiet(firstId, Duration.ofHours(1));
    List<String> before = daemon.callsFor(firstId);

    assertEquals(
        AgentRunState.QUEUED,
        row(queued.toString()).runState,
        "no stray pass placed the hand-queued agent");
    service.yieldBlocked();

    assertEquals(AgentRunState.YIELDED, row(firstId).runState);
    assertEquals(before, daemon.callsFor(firstId), "a yield makes no daemon call");
    assertTrue(service.isStarted(UUID.fromString(firstId)), "the harness keeps running");

    // Spoken to, the yielded agent runs again at once and hears it now.
    AgentService.Delivery delivery = service.deliver("w-first", "your answer", false);
    assertTrue(delivery.resumed());
    assertEquals(
        "The agent had yielded its workspace slot while it waited for input; it runs again and"
            + " hears this now.",
        delivery.detail());
    service.reconcile();
    assertEquals(AgentRunState.RUNNING, row(firstId).runState);
    assertTrue(daemon.callsFor(firstId).contains("turn " + slot + " " + firstId + " your answer"));
    liveness.markDead(slot);
  }

  /** The agent waited for input since {@code ago}, and nothing came since: no frame, no turn. */
  private void backdateQuiet(String agentId, Duration ago) {
    Instant at = Instant.now().minus(ago);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(UUID.fromString(agentId));
              row.waitingSince = at;
              row.lastActivityAt = at;
            });
  }

  @Test
  void aTurnJustTypedIntoAWaitingAgentIsNotYieldedFromUnderIt() {
    // qits-1511: typing no longer clears waitingSince, so the yield must not read the old clock in
    // the seconds before the turn's UserPromptSubmit arrives.
    AgentService.Dispatch first = dispatch("w-typed-yield", true, null);
    String firstId = first.agent().agentId();
    Long slot = first.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      assertTrue(service.isStarted(UUID.fromString(firstId)));
      service.awaitSchedulerIdle();
      backdateQuiet(firstId, Duration.ofHours(1));
      service.deliver("w-typed-yield", "your answer", false);
      service.reconcile();
      assertTrue(
          daemon.callsFor(firstId).contains("turn " + slot + " " + firstId + " your answer"));
      assertNull(row(firstId).pendingText, "said");
      assertNotNull(row(firstId).waitingSince, "typed is not taken");

      // The deliver and the pass above kick the scheduler (qits-1562); a pass still pending would
      // place the agent queued below, and with nothing queued the second yield below never happens.
      service.awaitSchedulerIdle();
      UUID queued = agentIn(null, true, AgentRunState.QUEUED);
      assertEquals(
          AgentRunState.QUEUED,
          row(queued.toString()).runState,
          "no stray pass placed the hand-queued agent");
      service.yieldBlocked();
      assertEquals(AgentRunState.RUNNING, row(firstId).runState, "not yielded right after its turn");

      // The harness swallowed the turn: no BUSY frame came, and it is quiet again. It yields.
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  agents.findById(UUID.fromString(firstId)).lastActivityAt =
                      Instant.now().minusSeconds(3600));
      service.awaitSchedulerIdle();
      assertEquals(
          AgentRunState.QUEUED,
          row(queued.toString()).runState,
          "no stray pass placed the hand-queued agent");
      service.yieldBlocked();
      assertEquals(AgentRunState.YIELDED, row(firstId).runState);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aYieldedAgentWithATurnRunsAgainBesideAnotherRunningAgent() {
    AgentService.Dispatch first = dispatch("w-beside", true, null);
    String firstId = first.agent().agentId();
    Long slot = first.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    // It yielded, and another agent took its slot and runs there.
    setRunState(firstId, AgentRunState.YIELDED);
    UUID other = agentIn(slot, true, AgentRunState.RUNNING);

    service.deliver("w-beside", "your answer", false);
    service.reconcile();

    assertEquals(AgentRunState.RUNNING, row(firstId).runState);
    assertEquals(AgentRunState.RUNNING, row(other.toString()).runState);
    assertTrue(daemon.callsFor(firstId).contains("turn " + slot + " " + firstId + " your answer"));
    assertEquals(
        1,
        daemon.starts().stream().filter(s -> s.agentId().equals(firstId)).count(),
        "it hears the turn in the harness it kept; it is not started again");
    liveness.markDead(slot);
  }

  private long startsOf(String agentId) {
    return daemon.starts().stream().filter(s -> s.agentId().equals(agentId)).count();
  }

  private AgentDaemon.Start lastStartOf(String agentId) {
    List<AgentDaemon.Start> starts =
        daemon.starts().stream().filter(s -> s.agentId().equals(agentId)).toList();
    return starts.get(starts.size() - 1);
  }

  /**
   * A reconnect forgets which agents were started on the daemon (qits-1212). A yielded agent keeps
   * its harness, so it is started again like a running one — with no turn and still YIELDED — and
   * hears entity updates again. Woken, it hears its turn in that harness: no second start.
   */
  @Test
  void aYieldedAgentIsStartedAgainAfterAReconnectAndIsNeverStartedTwice()
      throws InterruptedException {
    AgentService.Dispatch dispatched = dispatch("w-reconnect", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    assertEquals(1, startsOf(agentId));
    Thread.sleep(100);
    setRunState(agentId, AgentRunState.YIELDED);

    service.onDaemonConnection(slot);
    service.reconcile();

    assertTrue(service.isStarted(id), "the yielded agent holds a harness on the new connection");
    assertEquals(2, startsOf(agentId));
    assertNull(lastStartOf(agentId).instruction(), "a start-only carries no turn");
    assertEquals("session-" + agentId, lastStartOf(agentId).sessionId(), "it resumes its session");
    assertEquals(AgentRunState.YIELDED, row(agentId).runState, "started, not woken");

    // Entity updates reach it again.
    AgentService.EntityMark mark =
        service.markEntity("w-reconnect", new EntityFacts("A title", "IMPLEMENTED", false), null, null);
    assertTrue(mark.applied());
    assertTrue(daemon.callsFor(agentId).contains("entity " + slot + " " + agentId + " IMPLEMENTED"));

    // Another pass starts nothing: it is started on this connection.
    service.reconcile();
    assertEquals(2, startsOf(agentId));

    // Woken, it hears the turn in the harness it holds.
    service.deliver("w-reconnect", "your answer", false);
    service.reconcile();
    assertEquals(AgentRunState.RUNNING, row(agentId).runState);
    assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " your answer"));
    assertNull(row(agentId).pendingText);
    assertEquals(2, startsOf(agentId), "no agent ever gets a second harness from this service");
    liveness.markDead(slot);
  }

  /**
   * A restart of this service starts with nothing started (qits-1212). The drive starts a placed
   * yielded agent again and leaves its pending turn on the row, for the resume to say once it is
   * RUNNING: a start-only path never takes it.
   */
  @Test
  void aServiceRestartStartsAYieldedAgentAgainAndLeavesItsTurnPending()
      throws InterruptedException {
    AgentService.Dispatch dispatched = dispatch("w-restart", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    Thread.sleep(100);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(id);
              row.runState = AgentRunState.YIELDED;
              row.pendingText = "a wake";
            });

    service.forgetStarted();
    assertFalse(service.isStarted(id));
    service.driveRunning();

    assertTrue(service.isStarted(id));
    assertEquals(2, startsOf(agentId));
    assertNull(lastStartOf(agentId).instruction());
    AgentWorktree after = row(agentId);
    assertEquals(AgentRunState.YIELDED, after.runState);
    assertEquals("a wake", after.pendingText, "the pending turn is the resume's to say");
    assertFalse(
        daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("turn ")),
        "a start-only path says nothing");

    // The resume makes it RUNNING and the drive says the turn, in the harness it holds.
    service.reconcile();
    assertEquals(AgentRunState.RUNNING, row(agentId).runState);
    assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " a wake"));
    assertNull(row(agentId).pendingText);
    assertEquals(2, startsOf(agentId));
    liveness.markDead(slot);
  }

  /**
   * A restart of this service while the daemon keeps the harness (qits-1225): the drive starts the
   * running agent again, the daemon attaches to the harness and ignores the instruction, so the
   * pending turn stays on the row and the next pass says it as a turn.
   */
  @Test
  void aServiceRestartWithASurvivingHarnessSaysThePendingTurnAsATurn()
      throws InterruptedException {
    AgentService.Dispatch dispatched = dispatch("w-attach", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    assertEquals(1, startsOf(agentId));
    Thread.sleep(100);
    setPendingText(id, "a turn");

    service.forgetStarted();
    service.driveRunning();

    assertTrue(service.isStarted(id));
    assertEquals(2, startsOf(agentId));
    assertEquals("a turn", lastStartOf(agentId).instruction(), "the start still offers it");
    assertEquals("a turn", row(agentId).pendingText, "an attach launched nothing: still pending");
    assertFalse(
        daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("turn ")),
        "the start's pass says nothing more");

    service.driveRunning();

    assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " a turn"));
    assertNull(row(agentId).pendingText);
    assertEquals(2, startsOf(agentId), "said in the harness it kept: no third start");
    liveness.markDead(slot);
  }

  /**
   * A daemon restart takes the harness (qits-1225): the start launches a new one with the pending
   * turn as its opening turn, the row's text is cleared and no separate turn follows.
   */
  @Test
  void aDaemonRestartStartsTheAgentWithItsPendingTurn() throws InterruptedException {
    AgentService.Dispatch dispatched = dispatch("w-relaunch", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    service.reconcile();
    assertEquals(1, startsOf(agentId));
    Thread.sleep(100);
    setPendingText(id, "a turn");

    daemon.restart();
    service.forgetStarted();
    service.driveRunning();

    assertTrue(service.isStarted(id));
    assertEquals(2, startsOf(agentId));
    assertEquals("a turn", lastStartOf(agentId).instruction());
    assertNull(row(agentId).pendingText, "the new harness took it as its opening turn");

    service.driveRunning();

    assertFalse(
        daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("turn ")),
        "the turn is not said twice");
    assertEquals(2, startsOf(agentId));
    liveness.markDead(slot);
  }

  private void setPendingText(UUID id, String text) {
    QuarkusTransaction.requiringNew().run(() -> agents.findById(id).pendingText = text);
  }

  /** Only a written yield is a yield (qits-1212): a row that is no longer RUNNING yields nothing. */
  @Test
  void aYieldIsWrittenOnlyOverARunningAgent() {
    Long slot = runnerSlot();
    UUID running = agentIn(slot, false, AgentRunState.RUNNING);
    UUID yielded = agentIn(slot, false, AgentRunState.YIELDED);

    assertTrue(service.writeYield(running));
    assertEquals(AgentRunState.YIELDED, row(running.toString()).runState);
    assertFalse(service.writeYield(running), "a second write finds it yielded already");
    assertFalse(service.writeYield(yielded));
    assertFalse(service.writeYield(UUID.randomUUID()), "no row, no yield");
  }

  @Test
  void aYieldedAgentThatWorksAgainIsRunningAgain() {
    Long slot = runnerSlot();
    UUID id = agentIn(slot, false, AgentRunState.YIELDED);

    service.onActivity(row(id.toString()).workspaceId, id.toString(), Boolean.TRUE, "s-1", "Stop", System.currentTimeMillis());
    assertEquals(AgentRunState.YIELDED, row(id.toString()).runState, "still waiting: still yielded");

    service.onActivity(
        row(id.toString()).workspaceId,
        id.toString(),
        Boolean.FALSE,
        "s-1",
        "UserPromptSubmit",
        System.currentTimeMillis());
    assertEquals(AgentRunState.RUNNING, row(id.toString()).runState);
  }

  @Test
  void aFrameFromAnotherWorkspacesDaemonChangesNothing() {
    Long slot = runnerSlot();
    UUID id = agentIn(slot, false, AgentRunState.YIELDED);

    service.onActivity(
        slot + 1000, id.toString(), Boolean.FALSE, "s-x", "UserPromptSubmit", System.currentTimeMillis());

    AgentWorktree after = row(id.toString());
    assertEquals(AgentRunState.YIELDED, after.runState);
    assertNotEquals("s-x", after.sessionId);
  }

  @Test
  void aQueuedAgentTakesOnlyAnEmptyOrAnAllYieldedWorkspace() {
    Long slot = runnerSlot();
    UUID running = agentIn(slot, false, AgentRunState.RUNNING);
    UUID queued = agentIn(null, false, AgentRunState.QUEUED);
    UUID second = agentIn(null, false, AgentRunState.QUEUED);

    service.placeQueued();
    assertEquals(AgentRunState.QUEUED, row(queued.toString()).runState, "its agent runs");

    setRunState(running.toString(), AgentRunState.YIELDED);
    service.placeQueued();

    AgentWorktree placed = row(queued.toString());
    assertEquals(AgentRunState.RUNNING, placed.runState);
    assertEquals(slot, placed.workspaceId);
    assertEquals(
        AgentRunState.QUEUED,
        row(second.toString()).runState,
        "the slot is taken again: one pass does not book it twice");
  }

  @Test
  void aQueuedAgentSkipsAWorkspaceWhoseYieldedAgentHasATurnPending() {
    Long slot = runnerSlot();
    UUID yielded = agentIn(slot, false, AgentRunState.YIELDED);
    QuarkusTransaction.requiringNew().run(() -> agents.findById(yielded).pendingText = "a wake");
    UUID queued = agentIn(null, false, AgentRunState.QUEUED);

    service.placeQueued();
    assertEquals(
        AgentRunState.QUEUED,
        row(queued.toString()).runState,
        "the yielded agent is about to resume: its slot is not all-yielded");
    assertNull(row(queued.toString()).workspaceId);

    QuarkusTransaction.requiringNew().run(() -> agents.findById(yielded).pendingText = null);
    service.placeQueued();
    assertEquals(AgentRunState.RUNNING, row(queued.toString()).runState);
    assertEquals(slot, row(queued.toString()).workspaceId);
  }

  @Test
  void aQueuedAgentIsNeverPlacedWhereALiveAgentHoldsItsWrapperBranch() {
    Long slot = runnerSlot();
    // An OBSOLETE agent that yielded: the slot reads as all-yielded, but its worktree holds the branch.
    UUID obsolete = agentIn(slot, false, AgentRunState.YIELDED);
    String branch = row(obsolete.toString()).wrapperBranch;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(obsolete);
              row.state = AgentState.OBSOLETE;
              row.obsoleteAt = Instant.now();
            });
    UUID sameBranch = agentIn(null, false, AgentRunState.QUEUED);
    QuarkusTransaction.requiringNew().run(() -> agents.findById(sameBranch).wrapperBranch = branch);
    UUID otherBranch = agentIn(null, false, AgentRunState.QUEUED);

    service.placeQueued();

    AgentWorktree waiting = row(sameBranch.toString());
    assertEquals(AgentRunState.QUEUED, waiting.runState, "git would refuse it the branch there");
    assertNull(waiting.workspaceId);
    AgentWorktree placed = row(otherBranch.toString());
    assertEquals(AgentRunState.RUNNING, placed.runState, "another branch takes the slot");
    assertEquals(slot, placed.workspaceId);
  }

  @Test
  void aRefusedStartIsStoredOnTheAgentAndAnAcceptedOneClearsIt() {
    AgentService.Dispatch dispatched = dispatch("w-refused", true, "go");
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    String detail = "fatal: 'ticket/w-refused' is already checked out at '/workspace/agents/x'";
    daemon.refuseStarts(detail);
    try {
      liveness.markLive(slot);
      service.reconcile();

      AgentWorktree refused = row(agentId);
      assertEquals(detail, refused.startRefusal);
      assertNotNull(refused.startRefusedAt);
      assertEquals(AgentRunState.RUNNING, refused.runState, "the scheduler keeps trying");
      AgentDto view = service.get(UUID.fromString(agentId));
      assertEquals(detail, view.startRefusal());
      assertEquals(refused.startRefusedAt, view.startRefusedAt());

      service.reconcile();
      assertEquals(
          refused.startRefusedAt,
          row(agentId).startRefusedAt,
          "the same refusal again is not a new one");

      daemon.acceptStarts();
      service.reconcile();

      AgentWorktree accepted = row(agentId);
      assertTrue(service.isStarted(UUID.fromString(agentId)));
      assertNull(accepted.startRefusal);
      assertNull(accepted.startRefusedAt);
      assertNull(service.get(UUID.fromString(agentId)).startRefusal());
    } finally {
      daemon.acceptStarts();
      liveness.markDead(slot);
    }
  }

  /**
   * An admin slot of this test's wrapper, made by hand, that never came up: FAILED with the
   * runner's wording, status still ACTIVE (qits-1233). By hand, because a slot a pass creates is
   * started in the background, and that start would overwrite the status.
   */
  private Long failedSlot() {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Workspace row = new Workspace();
              row.repositoryId = repoId;
              row.workspaceId = "ws-" + UUID.randomUUID().toString().substring(0, 8);
              row.status = WorkspaceStatus.ACTIVE;
              row.runtimeStatus = WorkspaceRuntimeStatus.FAILED;
              row.runtimeError = "no workspace-daemon dialed home within 30000ms";
              row.placement = WorkspacePlacement.DIRECT;
              row.admin = true;
              workspaces.persist(row);
              return row.id;
            });
  }

  @Test
  void anAgentWhoseWorkspaceNeverCameUpIsQueuedForAnotherAndSaysWhy() {
    // qits-1233: the workspace went FAILED (status still ACTIVE) and the agent stayed RUNNING in
    // it, never started and with no refusal, until a person discarded it.
    Long failed = failedSlot();
    UUID id = agentIn(failed, true, AgentRunState.RUNNING);
    createdAgents.add(id);
    String agentId = id.toString();

    service.reconcile();

    AgentWorktree requeued = row(agentId);
    assertNotEquals(failed, requeued.workspaceId, "taken out of the workspace that never came up");
    assertNotNull(requeued.startRefusal, "its view says why it does not run");
    assertTrue(requeued.startRefusal.contains("did not come up"), requeued.startRefusal);
    assertTrue(
        requeued.startRefusal.contains("no workspace-daemon dialed home"), requeued.startRefusal);

    service.reconcile();

    AgentWorktree placed = row(agentId);
    assertEquals(AgentRunState.RUNNING, placed.runState);
    assertNotNull(placed.workspaceId);
    assertNotEquals(failed, placed.workspaceId, "the empty FAILED workspace is offered as no slot");

    // The FAILED slot, empty now, is retired once past the orphan grace (created_at is not
    // updatable through the entity).
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                workspaces
                    .getEntityManager()
                    .createNativeQuery("update workspace set created_at = ?1 where id = ?2")
                    .setParameter(1, Instant.now().minusSeconds(3600))
                    .setParameter(2, failed)
                    .executeUpdate());
    service.removeEmptyWorkspaces();
    assertEquals(WorkspaceStatus.ABANDONED, workspace(failed).status);

    // A second workspace that fails in a row: queued again, but not placed again at once.
    Long second = failedSlot();
    QuarkusTransaction.requiringNew().run(() -> agents.findById(id).workspaceId = second);
    service.reconcile();
    service.reconcile();

    AgentWorktree held = row(agentId);
    assertEquals(AgentRunState.QUEUED, held.runState, "a runner that keeps failing is not hammered");
    assertNull(held.workspaceId);
    assertTrue(held.startRefusal.contains("failure 2 in a row"), held.startRefusal);
  }

  /** {@link #failedSlot()} with the given runtime error. */
  private Long failedSlot(String error) {
    Long slot = failedSlot();
    QuarkusTransaction.requiringNew().run(() -> workspaces.findById(slot).runtimeError = error);
    return slot;
  }

  /** The agent placed, RUNNING, in {@code slot}, as a placement would leave it. */
  private void placeIn(UUID id, Long slot) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(id);
              row.workspaceId = slot;
              row.runState = AgentRunState.RUNNING;
            });
  }

  @Test
  void anAgentWhoseWorkspacesKeepFailingTheSameWayIsStoppedAndItsItemBlocked() {
    // qits-3007 (qits-3001): two agents were requeued through 25+ slots that each failed the same
    // way, and their items read PROVISIONING for nine hours. The slots fail as a provision deadline
    // forced short leaves them: FAILED, with the runner's sentence.
    UUID id = agentIn(null, true, AgentRunState.QUEUED);
    createdAgents.add(id);
    String agentId = id.toString();
    String workId = row(agentId).workId;
    List<Long> tried = new ArrayList<>();
    for (int failure = 1; failure <= 3; failure++) {
      Long slot =
          failedSlot("Workspace ws-" + failure + "abc did not finish provisioning within 60" + failure + "s");
      tried.add(slot);
      placeIn(id, slot);
      service.reconcile();
      AgentWorktree after = row(agentId);
      assertNotEquals(slot, after.workspaceId, "taken out of the slot that never came up");
      if (failure < 3) {
        assertEquals(failure, after.provisionFailures, "counted on the row");
        assertTrue(blocker.blocksFor(workId).isEmpty(), "not blocked before the limit");
      }
    }

    AgentWorktree stopped = row(agentId);
    assertEquals(AgentRunState.STOPPED, stopped.runState, "not queued for a fourth slot");
    assertNull(stopped.workspaceId);
    assertEquals(0, stopped.provisionFailures, "a restart starts it with a fresh count");
    assertTrue(stopped.startRefusal.contains("3 times in a row"), stopped.startRefusal);
    for (Long slot : tried) {
      assertTrue(stopped.startRefusal.contains("workspace " + slot), stopped.startRefusal);
    }

    List<FakeWorkItemBlocker.Block> blocks = blocker.blocksFor(workId);
    assertEquals(1, blocks.size(), "its item is blocked, once");
    assertTrue(blocks.get(0).reason().contains("did not finish provisioning"), blocks.get(0).reason());
    assertTrue(blocks.get(0).reason().contains("workspace " + tried.get(0)), blocks.get(0).reason());
    List<AgentStopped> stops = announced.of(AgentStopped.class, e -> e.agentId().equals(agentId));
    assertEquals(1, stops.size());
    assertEquals(AgentService.PROVISION_FAILURES_BY, stops.get(0).by());
    assertEquals(
        AgentSlot.NONE, service.get(id).slot(), "qits-3174: it holds no slot, so none is lost");

    // No further slot: the scheduler never places a STOPPED agent.
    service.reconcile();
    service.reconcile();
    AgentWorktree still = row(agentId);
    assertEquals(AgentRunState.STOPPED, still.runState);
    assertNull(still.workspaceId);
    assertEquals(1, blocker.blocksFor(workId).size());

    // A person's restart gives it a fresh count: one more failure queues it again.
    service.restart(id, "dev");
    Long again = failedSlot("Workspace ws-9abc did not finish provisioning within 600s");
    placeIn(id, again);
    service.reconcile();
    AgentWorktree requeued = row(agentId);
    assertNotEquals(AgentRunState.STOPPED, requeued.runState);
    assertEquals(1, requeued.provisionFailures);
  }

  /**
   * A TARGET slot whose self-provision failed, past the orphan grace, as a provision deadline leaves
   * it: FAILED with {@code error}, its lease gone.
   */
  private Long failedTargetSlot(String error) {
    Long slot = runnerSlot();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Workspace row = workspaces.findById(slot);
              row.runtimeStatus = WorkspaceRuntimeStatus.FAILED;
              row.runtimeError = error;
              workspaces
                  .getEntityManager()
                  .createNativeQuery("update workspace set created_at = ?1 where id = ?2")
                  .setParameter(1, Instant.now().minusSeconds(3600))
                  .setParameter(2, slot)
                  .executeUpdate();
            });
    return slot;
  }

  private void failAgain(Long slot, String error) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Workspace row = workspaces.findById(slot);
              row.runtimeStatus = WorkspaceRuntimeStatus.FAILED;
              row.runtimeError = error;
              row.leaseId = null;
            });
  }

  @Test
  void aFailedTargetSlotIsStartedAgainInPlaceKeepingItsVolumeUntilTheLimit() {
    // qits-3002 (qits-3001): each slot that failed at its deadline was discarded with its volume,
    // and the requeued agent started a fresh clone of the wrapper and its submodules in a new one.
    noLeaseWaits();
    String deadline = "Workspace ws-1abc did not finish provisioning within 600s";
    Long slot = failedTargetSlot(deadline);
    UUID id = agentIn(slot, false, AgentRunState.RUNNING);
    createdAgents.add(id);
    String agentId = id.toString();

    service.reconcile();

    AgentWorktree requeued = row(agentId);
    assertEquals(AgentRunState.QUEUED, requeued.runState, "not placed in a FAILED slot");
    assertNull(requeued.workspaceId);
    assertEquals(1, requeued.provisionFailures, "the qits-3007 count is the same");
    assertTrue(requeued.startRefusal.contains("again in place"), requeued.startRefusal);
    assertEquals(
        WorkspaceStatus.ACTIVE, workspace(slot).status, "kept, past the orphan grace and empty");

    // The next pass starts the same row again: its lease is the row's own, so qits-system grants
    // it on the target that holds its work volume.
    service.reconcile();
    service.awaitSlotStartsIdle();
    Workspace restarted = workspace(slot);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, restarted.runtimeStatus);
    assertNotNull(restarted.leaseId, "a new lease of the same row");
    assertEquals(slot.longValue(), targets.request(restarted.leaseId).rowId());
    assertEquals(AgentRunState.QUEUED, row(agentId).runState, "placed once it left FAILED");

    service.reconcile();
    AgentWorktree placed = row(agentId);
    assertEquals(slot, placed.workspaceId, "placed back in its own slot, not a fresh one");
    assertEquals(AgentRunState.RUNNING, placed.runState);
    assertEquals(1, slots().size(), "no further slot was made for it");

    // It fails again the same way: counted once more, and the slot is still kept.
    failAgain(slot, deadline);
    service.reconcile();
    AgentWorktree second = row(agentId);
    assertEquals(2, second.provisionFailures, "one per failure, across the in-place restarts");
    assertEquals(AgentRunState.QUEUED, second.runState);
    assertEquals(WorkspaceStatus.ACTIVE, workspace(slot).status);

    // The third reaches the qits-3007 limit: STOPPED, and the slot goes with its volume.
    service.awaitSlotStartsIdle();
    placeIn(id, slot);
    failAgain(slot, deadline);
    service.reconcile();
    AgentWorktree stopped = row(agentId);
    assertEquals(AgentRunState.STOPPED, stopped.runState);
    assertTrue(stopped.startRefusal.contains("3 times in a row"), stopped.startRefusal);
    assertEquals(WorkspaceStatus.ABANDONED, workspace(slot).status, "discarded at the limit");
    service.awaitSlotStartsIdle();
  }

  @Test
  void aFailedTargetSlotWhoseCloneIsCorruptIsDiscardedAndTheAgentGetsAFreshOne() {
    // qits-3002: a cut-off clone the daemon calls unusable is not started over again.
    noLeaseWaits();
    Long slot =
        failedTargetSlot(
            "the existing checkout at /workspace is not a usable checkout: it has no HEAD commit,"
                + " the trace of a clone that was cut off");
    UUID id = agentIn(slot, false, AgentRunState.RUNNING);
    createdAgents.add(id);
    String agentId = id.toString();

    service.reconcile();

    AgentWorktree requeued = row(agentId);
    assertEquals(1, requeued.provisionFailures);
    assertTrue(requeued.startRefusal.contains("another workspace"), requeued.startRefusal);
    assertEquals(WorkspaceStatus.ABANDONED, workspace(slot).status, "its volume is discarded");
  }

  @Test
  void aDifferentCauseStartsTheCountAgain() {
    // qits-3007: only failures in a row with the same cause add up to a stop.
    UUID id = agentIn(null, true, AgentRunState.QUEUED);
    createdAgents.add(id);
    String agentId = id.toString();
    for (String error :
        List.of(
            "no workspace-daemon dialed home within 30000ms",
            "no workspace-daemon dialed home within 30000ms",
            "the clone of the wrapper failed: connection reset")) {
      placeIn(id, failedSlot(error));
      service.reconcile();
    }

    AgentWorktree row = row(agentId);
    assertNotEquals(AgentRunState.STOPPED, row.runState);
    assertEquals(1, row.provisionFailures);
    assertEquals("the clone of the wrapper failed: connection reset", row.provisionFailureCause);
    assertTrue(blocker.blocksFor(row.workId).isEmpty());
  }

  @Test
  void manyProvisionFailuresOfOneCauseForARepositoryRaiseOneErrorAnHour() {
    // qits-3007: the requeue loop is itself a signal, one ERROR per repository, cause and hour.
    String repository = "alarm-" + UUID.randomUUID();
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    for (int i = 0; i < 4; i++) {
      assertFalse(service.noteProvisionFailure(repository, "cause", now.plusSeconds(i)));
    }
    assertTrue(service.noteProvisionFailure(repository, "cause", now.plusSeconds(4)), "the 5th");
    assertFalse(service.noteProvisionFailure(repository, "cause", now.plusSeconds(5)), "once");
    assertFalse(
        service.noteProvisionFailure(repository, "another cause", now.plusSeconds(6)),
        "counted per cause");
    for (int i = 0; i < 4; i++) {
      assertFalse(
          service.noteProvisionFailure(repository, "cause", now.plusSeconds(7200 + i)),
          "the window starts again");
    }
    assertTrue(service.noteProvisionFailure(repository, "cause", now.plusSeconds(7204)));
  }

  @Test
  void anAgentWhoseWorktreeIsInTheFailedWorkspaceWaitsForItAndSaysWhyOnce() {
    // qits-1233: moving it would let the empty slot be discarded, volume and worktree with it.
    Long failed = failedSlot();
    UUID startedThere = agentIn(failed, true, AgentRunState.RUNNING);
    UUID legacy = agentIn(failed, true, AgentRunState.RUNNING);
    createdAgents.add(startedThere);
    createdAgents.add(legacy);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              agents.findById(startedThere).startedWorkspaceId = failed;
              agents.findById(startedThere).commandId = "cmd-earlier";
              // A row from before started_workspace_id: started somewhere, recorded nowhere.
              agents.findById(legacy).commandId = "cmd-earlier";
            });

    service.reconcile();

    for (UUID id : List.of(startedThere, legacy)) {
      AgentWorktree waiting = row(id.toString());
      assertEquals(failed, waiting.workspaceId, "it stays where its worktree is");
      assertEquals(AgentRunState.RUNNING, waiting.runState);
      assertNotNull(waiting.startRefusal);
      assertTrue(
          waiting.startRefusal.contains("the agent's worktree is there"), waiting.startRefusal);
    }
    Instant first = row(startedThere.toString()).startRefusedAt;
    service.reconcile();
    assertEquals(first, row(startedThere.toString()).startRefusedAt, "said once, not every pass");
    // The turn's start of the slot runs off the pass (qits-2265): settled before the next test.
    service.awaitSlotStartsIdle();
  }

  @Test
  void anAgentThatNeverStartedOnAFailedWorkspaceWhoseDaemonIsLiveIsQueuedForAnother() {
    // qits-1750 (ws-6054): the daemon connected and stayed registered, but its clone hung and its
    // API never bound, so every start went unanswered and the agent sat placed and silent.
    Long failed = failedSlot();
    UUID id = agentIn(failed, true, AgentRunState.RUNNING);
    createdAgents.add(id);
    String agentId = id.toString();
    daemon.leaveStartsUnanswered();
    liveness.markLive(failed);
    try {
      service.reconcile();

      // Queued, and possibly placed on another slot by the same pass: only where it is not counts.
      AgentWorktree requeued = row(agentId);
      assertNotEquals(failed, requeued.workspaceId, "taken out of the workspace that never came up");
      assertNotNull(requeued.startRefusal, "its view says why it does not run");
      assertTrue(requeued.startRefusal.contains("did not come up"), requeued.startRefusal);
      List<AgentRequeued> events =
          announced.of(AgentRequeued.class, e -> e.agentId().equals(agentId));
      assertEquals(1, events.size());
      assertEquals(AgentRequeued.WORKSPACE_FAILED, events.get(0).reason());
    } finally {
      daemon.acceptStarts();
      liveness.markDead(failed);
    }
  }

  @Test
  void anAgentThatStartedOnAFailedWorkspaceWhoseDaemonIsLiveStaysPlaced() {
    // qits-1750: a live daemon on the FAILED slot may still hold this agent's worktree.
    Long failed = failedSlot();
    UUID id = agentIn(failed, true, AgentRunState.RUNNING);
    createdAgents.add(id);
    String agentId = id.toString();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              agents.findById(id).startedWorkspaceId = failed;
              agents.findById(id).commandId = "cmd-earlier";
            });
    daemon.leaveStartsUnanswered();
    liveness.markLive(failed);
    try {
      service.reconcile();

      AgentWorktree placed = row(agentId);
      assertEquals(failed, placed.workspaceId, "it stays where its worktree is");
      assertEquals(AgentRunState.RUNNING, placed.runState);
      assertTrue(announced.of(AgentRequeued.class, e -> e.agentId().equals(agentId)).isEmpty());
    } finally {
      daemon.acceptStarts();
      liveness.markDead(failed);
    }
  }

  @Test
  void anAcceptedStartRecordsWhereTheWorktreeLives() {
    AgentService.Dispatch dispatched = dispatch("w-started-where", true, "go");
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      assertEquals(slot, row(dispatched.agent().agentId()).startedWorkspaceId);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aReleasedBranchMakesItsAgentsObsoleteOnceVerifiedAndTheSweepRemovesThemOnceIdle() {
    // qits-1605: the release comes first, while the item is open; the agent stays ACTIVE until the
    // item is VERIFIED, and the pass then makes it OBSOLETE with the release's refs.
    AgentService.Dispatch dispatched = dispatch("w-release", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    UUID id = UUID.fromString(agentId);

    AgentService.Resolution resolution = releaseWrapperMidItem(agentId);
    assertTrue(resolution.resolved());

    // Not VERIFIED yet: nothing is obsolete, nothing is removed.
    liveness.markLive(slot);
    service.reconcile(); // deterministically past the agent's start, so it stops touching lastActivityAt
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(id).lastActivityAt = Instant.now().minusSeconds(3600));
    service.reconcile();
    assertEquals(AgentState.ACTIVE, row(agentId).state);
    assertEquals(List.of(), obsoleteEventsOf(agentId));

    // Active just now, so the pass the mark kicks obsoletes it but does not sweep it yet.
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(id).lastActivityAt = Instant.now());
    service.markEntity("w-release", new EntityFacts("A title", "VERIFIED", false), null, null);
    service.awaitSchedulerIdle();
    service.obsoleteReleasedClosed();
    AgentWorktree obsolete = row(agentId);
    assertEquals(AgentState.OBSOLETE, obsolete.state, "released and closed");
    assertNotNull(obsolete.obsoleteAt);
    List<AgentObsolete> events = obsoleteEventsOf(agentId);
    assertEquals(1, events.size(), events.toString());
    assertEquals("ticket/w-release", events.get(0).branch());
    assertEquals("2026.1.1", events.get(0).version(), "the release that consumed the branch");
    assertEquals("abc", events.get(0).commitSha());

    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(id).lastActivityAt = Instant.now().minusSeconds(3600));
    service.cleanUp();

    AgentWorktree removed = row(agentId);
    assertEquals(AgentState.REMOVED, removed.state);
    assertNull(removed.commissionedTokenId, "the credential went with it");
    assertTrue(daemon.callsFor(agentId).contains("remove " + slot + " " + agentId + " force=false"));

    service.removeEmptyWorkspaces();
    assertEquals(WorkspaceStatus.ABANDONED, workspace(slot).status, "the empty slot goes too (D2)");
    liveness.markDead(slot);
  }

  @Test
  void aReleaseOfAVerifiedItemsBranchMakesItsAgentObsoleteAtOnce() {
    // qits-1605: the item closed first; the release completes the pair and ends the agent itself.
    AgentService.Dispatch dispatched = dispatch("w-release-verified", true, null);
    String agentId = dispatched.agent().agentId();
    service.markEntity(
        "w-release-verified", new EntityFacts("A title", "VERIFIED", false), null, null);
    service.awaitSchedulerIdle();
    assertEquals(AgentState.ACTIVE, row(agentId).state, "closed but unreleased: still ACTIVE");

    AgentService.Resolution resolution =
        service.resolveReleasedBranch(repoId, "ticket/w-release-verified", "2026.2.2", "def", null);

    assertTrue(resolution.resolved());
    assertEquals(List.of(agentId), resolution.agentIds());
    AgentWorktree obsolete = row(agentId);
    assertEquals(AgentState.OBSOLETE, obsolete.state);
    assertNotNull(obsolete.obsoleteAt);
    List<AgentObsolete> events = obsoleteEventsOf(agentId);
    assertEquals(1, events.size(), events.toString());
    assertEquals("2026.2.2", events.get(0).version());
    assertEquals("def", events.get(0).commitSha());
  }

  @Test
  void anOpenItemsAgentStaysActiveAcrossAReleaseOfItsBranch() {
    // qits-1605: the wrapper released before the item's other repositories and before VERIFIED;
    // the agent still works, so it is not OBSOLETE, and nothing the pass does takes it away.
    AgentService.Dispatch dispatched = dispatch("w-release-open", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    service.markEntity(
        "w-release-open", new EntityFacts("A title", "IMPLEMENTING", false), null, null);
    liveness.markLive(slot);
    try {
      service.reconcile();
      releaseWrapperMidItem(agentId);
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  agents.findById(UUID.fromString(agentId)).lastActivityAt =
                      Instant.now().minusSeconds(3600));
      service.reconcile();

      AgentWorktree left = row(agentId);
      assertEquals(AgentState.ACTIVE, left.state);
      assertNull(left.obsoleteAt);
      assertEquals(List.of(), obsoleteEventsOf(agentId));
      assertFalse(daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")));
      assertEquals(agentId, service.deliver("w-release-open", "go on", false).agentId());
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDispatchAfterTheReleaseClearsItsMarkSoAnUnreleasedCloseKeepsTheAgent() {
    // qits-1605: dispatched again on the consumed branch, the agent may make work that release
    // does not hold; closing the item alone must not end it. The next release records it again.
    AgentService.Dispatch dispatched = dispatch("w-release-again", true, null);
    String agentId = dispatched.agent().agentId();
    releaseWrapperMidItem(agentId);

    AgentService.Dispatch again = dispatch("w-release-again", true, "verify it");
    assertEquals(agentId, again.agent().agentId());
    AgentWorktree cleared = row(agentId);
    assertNull(cleared.branchConsumedAt);
    assertNull(cleared.consumedVersion);
    assertNull(cleared.consumedCommit);

    service.markEntity(
        "w-release-again", new EntityFacts("A title", "VERIFIED", false), null, null);
    service.awaitSchedulerIdle();
    service.obsoleteReleasedClosed();
    assertEquals(AgentState.ACTIVE, row(agentId).state, "closed, but its new work is unreleased");
    assertEquals(List.of(), obsoleteEventsOf(agentId));

    AgentService.Resolution resolution =
        service.resolveReleasedBranch(repoId, "ticket/w-release-again", "2026.3.3", "fed", null);
    assertEquals(List.of(agentId), resolution.agentIds(), "the next release ends it");
    assertEquals("2026.3.3", obsoleteEventsOf(agentId).get(0).version());
  }

  /**
   * An ACTIVE agent of a VERIFIED item on {@code branch} of a real origin, no release consumed: what
   * the step asks git about (qits-1605). YIELDED in a slot no lease runs and active just now, so no
   * pass drives it or sweeps it from under the test once it is OBSOLETE.
   */
  private UUID verifiedOnOrigin(String originRepo, String branch) {
    UUID id = UUID.randomUUID();
    Long slot = runnerSlot();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = new AgentWorktree();
              row.id = id;
              row.repositoryId = originRepo;
              row.workId = "w-merged-" + id;
              row.wrapperBranch = branch;
              row.workspaceId = slot;
              row.runState = AgentRunState.YIELDED;
              row.entityStatus = "VERIFIED";
              row.createdAt = Instant.now();
              row.lastActivityAt = Instant.now();
              row.gitRefs = "[]";
              agents.persist(row);
            });
    createdAgents.add(id);
    return id;
  }

  /** A real origin: {@code master} with two commits, registered with {@code master} as main. */
  private String origin() throws Exception {
    String originRepo = TestOrigin.create(originsDir, false);
    repositories.register(originRepo, "master");
    return originRepo;
  }

  @Test
  void aVerifiedAgentWhoseWrapperBranchSitsAtMainIsObsoleteWithNoRelease() throws Exception {
    // qits-1596: VERIFIED, its wrapper branch re-created at main for a release request that had
    // already folded, so no release ever called the resolution door; it sat ACTIVE for 2.5 h.
    String originRepo = origin();
    TestOrigin.branchAt(originsDir, originRepo, "ticket/at-main", "master");
    UUID id = verifiedOnOrigin(originRepo, "ticket/at-main");

    service.obsoleteReleasedClosed(Duration.ZERO);

    AgentWorktree obsolete = row(id.toString());
    assertEquals(AgentState.OBSOLETE, obsolete.state);
    assertNotNull(obsolete.obsoleteAt);
    List<AgentObsolete> events = obsoleteEventsOf(id.toString());
    assertEquals(1, events.size(), events.toString());
    assertEquals("ticket/at-main", events.get(0).branch());
    assertNull(events.get(0).version(), "nothing consumed the branch");
    assertNull(events.get(0).commitSha());
  }

  @Test
  void aVerifiedAgentWhoseWrapperBranchIsGoneIsObsolete() throws Exception {
    String originRepo = origin();
    UUID id = verifiedOnOrigin(originRepo, "ticket/gone");

    service.obsoleteReleasedClosed(Duration.ZERO);

    assertEquals(AgentState.OBSOLETE, row(id.toString()).state);
    assertEquals(1, obsoleteEventsOf(id.toString()).size());
  }

  @Test
  void aVerifiedAgentWhoseWrapperBranchIsAheadOfMainStaysActive() throws Exception {
    // Its pending release consumes the branch, and the door ends it then.
    String originRepo = origin();
    TestOrigin.branchAt(originsDir, originRepo, "ticket/ahead", "master");
    TestOrigin.commitOnBranch(
        originsDir, originRepo, "ticket/ahead", "work.txt", "unreleased\n", "unreleased work");
    UUID id = verifiedOnOrigin(originRepo, "ticket/ahead");

    service.obsoleteReleasedClosed(Duration.ZERO);

    assertEquals(AgentState.ACTIVE, row(id.toString()).state);
    assertEquals(List.of(), obsoleteEventsOf(id.toString()));

    AgentService.Resolution resolution =
        service.resolveReleasedBranch(originRepo, "ticket/ahead", "2026.4.4", "aaa", null);
    assertEquals(List.of(id.toString()), resolution.agentIds(), "its release ends it at once");
  }

  @Test
  void anUnreachableGitHostLeavesAVerifiedAgentActive() {
    // Fail closed: this repository has no origin at all, so the git host cannot be asked.
    UUID id = verifiedOnOrigin(repoId, "ticket/no-origin");

    service.obsoleteReleasedClosed(Duration.ZERO);

    assertEquals(AgentState.ACTIVE, row(id.toString()).state);
  }

  @Test
  void theGitQuestionIsAskedAtMostOncePerInterval() throws Exception {
    String originRepo = origin();
    TestOrigin.branchAt(originsDir, originRepo, "ticket/throttled", "master");
    TestOrigin.commitOnBranch(
        originsDir, originRepo, "ticket/throttled", "work.txt", "unreleased\n", "unreleased work");
    UUID id = verifiedOnOrigin(originRepo, "ticket/throttled");
    Duration hour = Duration.ofHours(1);

    service.obsoleteReleasedClosed(hour); // asked (here, or by a pass just before): ahead
    assertEquals(AgentState.ACTIVE, row(id.toString()).state);

    TestOrigin.deleteBranch(originsDir, originRepo, "ticket/throttled");
    service.obsoleteReleasedClosed(hour);
    assertEquals(AgentState.ACTIVE, row(id.toString()).state, "not asked again within the hour");

    service.obsoleteReleasedClosed(Duration.ZERO);
    assertEquals(AgentState.OBSOLETE, row(id.toString()).state, "asked again: the branch is gone");
  }

  @Test
  void aReleasedSubmoduleBranchTheAgentPushedMarksNobody() {
    // qits-1227: only the release of an agent's wrapper branch ends its work; a submodule branch it
    // pushed is released while the item goes on.
    AgentService.Dispatch dispatched = dispatch("w-pushed", true, null);
    String agentId = dispatched.agent().agentId();
    UUID id = UUID.fromString(agentId);
    QuarkusTransaction.requiringNew()
        .run(() -> branches.upsert(id, "service-repo", "ticket/w-pushed-fix", "abc", Instant.now()));

    AgentService.Resolution resolution =
        service.resolveReleasedBranch("service-repo", "ticket/w-pushed-fix", "2026.1.1", "abc", null);

    assertFalse(resolution.resolved());
    assertEquals(List.of(), resolution.agentIds());
    assertEquals(AgentState.ACTIVE, row(agentId).state);
  }

  @ParameterizedTest
  @ValueSource(strings = {"DONE", "DROPPED"})
  void theSweepRemovesAnObsoleteAgentWhoseItemIsDoneOrDropped(String status) {
    // qits-1219: an item does not only close as VERIFIED; DONE and DROPPED end it too.
    String workId = "w-" + status.toLowerCase(Locale.ROOT);
    AgentService.Dispatch dispatched = dispatch(workId, true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    UUID id = UUID.fromString(agentId);
    releaseWrapperOf(agentId);

    service.markEntity(workId, new EntityFacts("A title", status, false), null, null);
    liveness.markLive(slot);
    service.reconcile(); // deterministically past the agent's start, so it stops touching lastActivityAt
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(id).lastActivityAt = Instant.now().minusSeconds(3600));
    service.cleanUp();

    assertEquals(AgentState.REMOVED, row(agentId).state);
    liveness.markDead(slot);
  }

  /**
   * An ACTIVE, started agent whose item is then marked {@code status}, idle for an hour, with
   * {@code script} run against the daemon first. No release: nothing but the status moves it.
   */
  private String closedUnreleased(String workId, String status, Consumer<String> script) {
    AgentService.Dispatch dispatched = dispatch(workId, true, null);
    String agentId = dispatched.agent().agentId();
    liveness.markLive(dispatched.agent().workspaceRowId());
    service.reconcile(); // deterministically past the agent's start
    script.accept(agentId);
    service.markEntity(workId, new EntityFacts(null, status, false), null, null);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                agents.findById(UUID.fromString(agentId)).lastActivityAt =
                    Instant.now().minusSeconds(3600));
    return agentId;
  }

  private List<AgentObsolete> obsoleteEventsOf(String agentId) {
    return announced.of(AgentObsolete.class, e -> e.agentId().equals(agentId));
  }

  @Test
  void aDroppedItemsIdleCleanAgentIsRemovedWithoutARelease() {
    // qits-1276: only a release made an agent OBSOLETE, and a dropped item's branch is never
    // released, so its agent stayed ACTIVE for good, holding its slot.
    String agentId = closedUnreleased("w-dropped-clean", "DROPPED", id -> {});
    Long slot = row(agentId).workspaceId;
    try {
      service.reconcile();

      AgentWorktree removed = row(agentId);
      assertEquals(AgentState.REMOVED, removed.state);
      assertNotNull(removed.obsoleteAt, "made OBSOLETE first, by the drop");
      assertTrue(
          daemon.callsFor(agentId).contains("remove " + slot + " " + agentId + " force=false"));
      AgentRemoved event =
          announced.of(AgentRemoved.class, e -> e.agentId().equals(agentId)).get(0);
      assertEquals(AgentRemoved.DROPPED_IDLE_CLEAN, event.reason());
      assertEquals("dropped, idle and clean", event.detail());
      List<AgentObsolete> obsolete = obsoleteEventsOf(agentId);
      assertEquals(1, obsolete.size(), obsolete.toString());
      assertEquals("ticket/w-dropped-clean", obsolete.get(0).branch(), "its wrapper branch");
      assertNull(obsolete.get(0).version(), "nothing was released");
      assertNull(obsolete.get(0).commitSha());
      assertEquals(slot.toString(), obsolete.get(0).workspaceId());
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDroppedItemsAgentWithLeftoverWorkIsPromptedWithTheDroppedWording() {
    String agentId =
        closedUnreleased(
            "w-dropped-dirty",
            "DROPPED",
            id ->
                daemon.leftover(
                    id, new AgentDaemon.CleanupCheck(false, List.of("wrapper"), List.of())));
    Long slot = row(agentId).workspaceId;
    try {
      service.reconcile();

      AgentWorktree prompted = row(agentId);
      assertEquals(AgentState.OBSOLETE, prompted.state, "nothing is removed");
      assertNotNull(prompted.cleanupPromptedAt);
      String said =
          prompted.pendingText != null
              ? prompted.pendingText
              : daemon.callsFor(agentId).stream()
                  .filter(c -> c.startsWith("turn "))
                  .reduce((a, b) -> b)
                  .orElse("");
      assertTrue(said.contains(AgentService.DROPPED_CLEANUP_PROMPT), said);
      assertFalse(said.contains(AgentService.CLEANUP_PROMPT), "not the released wording: " + said);
      assertTrue(said.contains("uncommitted changes in wrapper"), said);
      assertFalse(
          daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")),
          "leftover work is never deleted");
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aRowAlreadyStuckOnDroppedIsHealedByAPassAlone() {
    // qits-1276: the rows that were stuck before the fix took their DROPPED long ago; no new mark
    // will come for them.
    AgentService.Dispatch dispatched = dispatch("w-dropped-stuck", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                AgentWorktree row = agents.findById(UUID.fromString(agentId));
                row.entityStatus = "dropped"; // any case
                row.lastActivityAt = Instant.now().minusSeconds(3600);
              });

      service.reconcile();

      assertEquals(AgentState.REMOVED, row(agentId).state);
      assertEquals(1, obsoleteEventsOf(agentId).size());
    } finally {
      liveness.markDead(slot);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"VERIFIED", "DONE"})
  void anUnreleasedAgentOfAVerifiedOrDoneItemStaysActive(String status) {
    // Only a drop obsoletes without a release: a VERIFIED or DONE item's agent still has its own
    // work to release.
    String agentId =
        closedUnreleased("w-unreleased-" + status.toLowerCase(Locale.ROOT), status, id -> {});
    Long slot = row(agentId).workspaceId;
    try {
      service.reconcile();

      AgentWorktree left = row(agentId);
      assertEquals(AgentState.ACTIVE, left.state);
      assertNull(left.obsoleteAt);
      assertEquals(List.of(), obsoleteEventsOf(agentId));
      assertFalse(daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")));
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDroppedItemReopenedAndDispatchedAgainRevivesItsAgentAndKeepsIt() {
    // qits-1276: a revived agent's row may still read DROPPED (a dispatch whose facts name no
    // status); the pass must not obsolete it straight back.
    AgentService.Dispatch first = dispatch("w-reopened", true, "first phase");
    String agentId = first.agent().agentId();
    Long slot = first.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      service.markEntity("w-reopened", new EntityFacts(null, "DROPPED", false), null, null);
      service.reconcile();
      assertEquals(
          AgentState.OBSOLETE, row(agentId).state, "the drop obsoletes it; active lately, so kept");

      AgentService.Dispatch again =
          service.dispatch(
              new AgentService.AgentRequest(
                  repoId,
                  "ticket/w-reopened",
                  "w-reopened",
                  "w-reopened",
                  "w-reopened",
                  null,
                  true,
                  null,
                  "reopened: go on",
                  null));

      assertEquals(agentId, again.agent().agentId(), "the same agent, revived");
      assertFalse(again.fresh());
      AgentWorktree revived = row(agentId);
      assertEquals(AgentState.ACTIVE, revived.state);
      assertNotEquals("DROPPED", revived.entityStatus, "the stale word is gone");
      assertEquals(1, liveRowsOf("w-reopened"));

      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  agents.findById(UUID.fromString(agentId)).lastActivityAt =
                      Instant.now().minusSeconds(3600));
      service.reconcile();

      assertEquals(AgentState.ACTIVE, row(agentId).state, "stays ACTIVE across a pass");
      assertEquals(1, obsoleteEventsOf(agentId).size(), "obsoleted once, by the drop only");

      // The item's next mark says what it is now; still ACTIVE.
      service.markEntity("w-reopened", new EntityFacts(null, "REPORTED", false), null, null);
      service.reconcile();
      assertEquals(AgentState.ACTIVE, row(agentId).state);
      assertEquals("REPORTED", row(agentId).entityStatus);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDroppedItemsRecentlyActiveAgentIsObsoleteButNotRemovedThatPass() {
    AgentService.Dispatch dispatched = dispatch("w-dropped-recent", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      service.markEntity("w-dropped-recent", new EntityFacts(null, "DROPPED", false), null, null);
      QuarkusTransaction.requiringNew()
          .run(() -> agents.findById(UUID.fromString(agentId)).lastActivityAt = Instant.now());

      service.reconcile();

      assertEquals(AgentState.OBSOLETE, row(agentId).state, "obsolete, but still standing");
      assertFalse(daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")));
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDroppedItemsAgentBusyInTheBackgroundIsObsoleteButNotRemoved() {
    String agentId =
        closedUnreleased(
            "w-dropped-busy",
            "DROPPED",
            id ->
                daemon.leftover(
                    id, new AgentDaemon.CleanupCheck(false, List.of("wrapper"), List.of(), true)));
    Long slot = row(agentId).workspaceId;
    try {
      service.reconcile();

      AgentWorktree left = row(agentId);
      assertEquals(AgentState.OBSOLETE, left.state);
      assertNull(left.cleanupPromptedAt, "no cleanup prompt typed into a working agent");
      assertFalse(daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")));
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aNonClosingStatusStillRemovesNothing() {
    AgentService.Dispatch dispatched = dispatch("w-implemented", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    UUID id = UUID.fromString(agentId);
    releaseWrapperOf(agentId);

    service.markEntity("w-implemented", new EntityFacts("A title", "IMPLEMENTED", false), null, null);
    liveness.markLive(slot);
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(id).lastActivityAt = Instant.now().minusSeconds(3600));
    service.cleanUp();

    assertEquals(AgentState.OBSOLETE, row(agentId).state, "IMPLEMENTED does not close the item");
    liveness.markDead(slot);
  }

  @Test
  void anItemWithTwoObsoleteAgentsMarksBothAndTheSweepRemovesBoth() {
    // qits-1219: `mark` used to write only the one row `findLiveByWorkId` picked, leaving an
    // older OBSOLETE agent's entityStatus frozen forever.
    AgentService.Dispatch first = dispatch("w-two-obsolete", true, null);
    String firstId = first.agent().agentId();
    Long firstSlot = first.agent().workspaceRowId();
    releaseWrapperOf(firstId);

    AgentService.Dispatch second =
        service.dispatch(
            new AgentService.AgentRequest(
                repoId,
                "epic/w-two-obsolete",
                "w-two-obsolete",
                "w-two-obsolete",
                null,
                "w-two-obsolete",
                true,
                null,
                "go",
                new EntityFacts("A title", "REFINED", false)));
    String secondId = second.agent().agentId();
    Long secondSlot = second.agent().workspaceRowId();
    assertNotEquals(firstId, secondId);
    releaseWrapperOf(secondId);
    assertEquals(2, liveRowsOf("w-two-obsolete"), "both agents stand, both OBSOLETE");

    service.markEntity("w-two-obsolete", new EntityFacts("A title", "DONE", false), null, null);

    assertEquals("DONE", row(firstId).entityStatus, "the older row is not left behind");
    assertEquals("DONE", row(secondId).entityStatus);

    liveness.markLive(firstSlot);
    liveness.markLive(secondSlot);
    service.reconcile(); // deterministically past both agents' starts
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              agents.findById(UUID.fromString(firstId)).lastActivityAt =
                  Instant.now().minusSeconds(3600);
              agents.findById(UUID.fromString(secondId)).lastActivityAt =
                  Instant.now().minusSeconds(3600);
            });
    service.cleanUp();

    assertEquals(AgentState.REMOVED, row(firstId).state);
    assertEquals(AgentState.REMOVED, row(secondId).state);
    liveness.markDead(firstSlot);
    liveness.markDead(secondSlot);
  }

  @Test
  void aRemovedAgentsEntityStatusFollowsALaterItemStatusChange() {
    // qits-1779: GET /workspaces/api/agents/{id} used to keep a REMOVED agent's entityStatus
    // frozen at the last value it saw while live, so an agent removed as VERIFIED still read
    // VERIFIED long after its item went DONE. mark() must write a removed agent's facts too, but
    // must not drive it: no daemon call, no place in the answer.
    AgentService.Dispatch dispatched = dispatch("w-removed-view", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    UUID id = UUID.fromString(agentId);
    service.awaitSchedulerIdle();

    service.markRemoved(id, AgentRemoved.DISCARDED, false, "removed for the test");
    assertEquals(AgentState.REMOVED, row(agentId).state);
    assertEquals(
        "REFINED", row(agentId).entityStatus, "its last live status, before the item moves on");

    List<String> callsBefore = daemon.callsFor(agentId);
    AgentService.EntityMark mark =
        service.markEntity("w-removed-view", new EntityFacts("A title", "DONE", false), null, null);
    service.awaitSchedulerIdle();

    assertNull(mark.agentId(), "no live agent of the item: the answer names none");
    assertEquals("DONE", row(agentId).entityStatus, "the removed agent's view follows its item too");
    assertEquals(
        callsBefore, daemon.callsFor(agentId), "a REMOVED agent triggers no daemon call");
    liveness.markDead(slot);
  }

  @Test
  void aStaleOlderObsoleteRowIsHealedByTheItemsCurrentStatus() {
    // qits-1219: judged by the item's CURRENT status (the newest live row), not the agent's own
    // possibly-frozen entityStatus.
    AgentService.Dispatch first = dispatch("w-stale", true, null);
    String firstId = first.agent().agentId();
    Long firstSlot = first.agent().workspaceRowId();
    releaseWrapperOf(firstId);

    AgentService.Dispatch second =
        service.dispatch(
            new AgentService.AgentRequest(
                repoId,
                "epic/w-stale",
                "w-stale",
                "w-stale",
                null,
                "w-stale",
                true,
                null,
                "go",
                new EntityFacts("A title", "REFINED", false)));
    String secondId = second.agent().agentId();
    Long secondSlot = second.agent().workspaceRowId();
    releaseWrapperOf(secondId);

    // The older row is stale, frozen on an in-progress status; the newer one is DONE.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              agents.findById(UUID.fromString(firstId)).entityStatus = "IMPLEMENTING";
              agents.findById(UUID.fromString(secondId)).entityStatus = "DONE";
            });

    liveness.markLive(firstSlot);
    liveness.markLive(secondSlot);
    service.reconcile(); // deterministically past both agents' starts
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              agents.findById(UUID.fromString(firstId)).lastActivityAt =
                  Instant.now().minusSeconds(3600);
              agents.findById(UUID.fromString(secondId)).lastActivityAt =
                  Instant.now().minusSeconds(3600);
            });

    service.cleanUp();

    assertEquals(
        AgentState.REMOVED,
        row(firstId).state,
        "healed: judged by the item's current status, not its own frozen one");
    assertEquals(AgentState.REMOVED, row(secondId).state);
    liveness.markDead(firstSlot);
    liveness.markDead(secondSlot);
  }

  @Test
  void leftoverWorkIsHandedBackToTheAgentNeverDeleted() {
    AgentService.Dispatch dispatched = dispatch("w-dirty", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    UUID id = UUID.fromString(agentId);
    liveness.markLive(slot);
    service.reconcile();
    daemon.leftover(
        agentId,
        new AgentDaemon.CleanupCheck(
            false,
            List.of("qits-ci-service"),
            List.of(new AgentDaemon.CleanupCheck.Unpushed("qits-ci-service", null, 2))));
    service.markEntity("w-dirty", new EntityFacts(null, "VERIFIED", false), null, null);
    service.resolveReleasedBranch(repoId, "ticket/w-dirty", "2026.1.1", "abc", null);
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(id).lastActivityAt = Instant.now().minusSeconds(3600));

    service.cleanUp();

    AgentWorktree prompted = row(agentId);
    assertEquals(AgentState.OBSOLETE, prompted.state, "nothing is removed");
    assertNotNull(prompted.cleanupPromptedAt);
    // The prompt is its next turn: still pending, or already said by a background pass.
    String said =
        prompted.pendingText != null
            ? prompted.pendingText
            : daemon.callsFor(agentId).stream()
                .filter(c -> c.startsWith("turn "))
                .reduce((a, b) -> b)
                .orElse("");
    assertTrue(said.contains(AgentService.CLEANUP_PROMPT), said);
    assertTrue(said.contains("2 unpushed commit(s) in qits-ci-service on a detached HEAD"), said);
    liveness.markDead(slot);
  }

  /** qits-1688: the check found work on the git host that is not on the default branch yet. */
  private static AgentDaemon.CleanupCheck inRelease() {
    return new AgentDaemon.CleanupCheck(
        true,
        List.of(),
        List.of(),
        List.of(new AgentDaemon.CleanupCheck.Unpushed("qits-ci-service", "ticket/w-1", 2)),
        false,
        false);
  }

  @Test
  void workInAReleaseWaitsForTheDefaultBranchAndAsksNothing() {
    // qits-1688: cleanup is tied to finalization. A release that has not reached main yet — or
    // one superseded by a request that has not — holds the work; nothing is asked of the agent.
    AgentService.Dispatch dispatched = dispatch("w-in-release", true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    UUID id = UUID.fromString(agentId);
    liveness.markLive(slot);
    try {
      service.reconcile();
      daemon.leftover(agentId, inRelease());
      service.markEntity("w-in-release", new EntityFacts(null, "VERIFIED", false), null, null);
      service.resolveReleasedBranch(repoId, "ticket/w-in-release", "2026.1.1", "abc", null);
      QuarkusTransaction.requiringNew()
          .run(() -> agents.findById(id).lastActivityAt = Instant.now().minusSeconds(3600));

      service.cleanUp();

      AgentWorktree waiting = row(agentId);
      assertEquals(AgentState.OBSOLETE, waiting.state, "not removed");
      assertNull(waiting.cleanupPromptedAt, "not prompted");
      assertNull(waiting.pendingText);
      assertFalse(daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")));
      assertTrue(
          announced
              .of(AgentCleanupDeferred.class, e -> e.agentId().equals(agentId))
              .stream()
              .anyMatch(e -> AgentCleanupDeferred.IN_RELEASE.equals(e.reason())));

      // The release that carries the work reaches the default branch: delivered.
      daemon.leftover(agentId, new AgentDaemon.CleanupCheck(true, List.of(), List.of()));
      service.cleanUp();

      assertEquals(AgentState.REMOVED, row(agentId).state);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDroppedItemsWorkInAReleaseDoesNotHoldItsCleanup() {
    // A dropped item's work never reaches the default branch, so nothing lost is enough.
    String agentId =
        closedUnreleased("w-dropped-in-release", "DROPPED", id -> daemon.leftover(id, inRelease()));
    Long slot = row(agentId).workspaceId;
    try {
      service.reconcile();

      assertEquals(AgentState.REMOVED, row(agentId).state);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aPersonsDiscardRefusesLeftoverWorkUnlessForced() {
    AgentService.Dispatch dispatched = dispatch("w-discard", true, null);
    String agentId = dispatched.agent().agentId();
    daemon.leftover(
        agentId, new AgentDaemon.CleanupCheck(false, List.of("wrapper"), List.of()));

    ConflictException refused =
        assertThrows(ConflictException.class, () -> service.discard(UUID.fromString(agentId), false));
    assertTrue(refused.getMessage().contains("uncommitted changes in wrapper"));

    AgentDto discarded = service.discard(UUID.fromString(agentId), true);
    assertEquals(AgentState.REMOVED, discarded.state());
  }

  @Test
  void aPersonsDiscardRefusesABusyAgentUnlessForced() {
    // qits-1238: a clean check with the harness still busy in the background (a subagent, a
    // monitor, a background shell) must not be read as nothing left to do, or discard would kill a
    // harness still working.
    AgentService.Dispatch dispatched = dispatch("w-discard-busy", true, null);
    String agentId = dispatched.agent().agentId();
    daemon.leftover(agentId, new AgentDaemon.CleanupCheck(true, List.of(), List.of(), true));

    ConflictException refused =
        assertThrows(
            ConflictException.class, () -> service.discard(UUID.fromString(agentId), false));
    assertEquals("AGENT_BUSY", refused.code());
    assertFalse(
        daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")),
        "no removal while it is busy");
    assertEquals(AgentState.ACTIVE, row(agentId).state, "still there, not removed");

    AgentDto discarded = service.discard(UUID.fromString(agentId), true);
    assertEquals(AgentState.REMOVED, discarded.state());
  }

  /** What {@link AgentService} logged while {@code run} ran, formatted. */
  private static List<String> logsOf(Runnable run) {
    List<String> logged = new CopyOnWriteArrayList<>();
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            logged.add(
                record.getParameters() == null
                    ? record.getMessage()
                    : String.format(record.getMessage(), record.getParameters()));
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    java.util.logging.Logger logger =
        java.util.logging.Logger.getLogger(AgentService.class.getName());
    logger.addHandler(capture);
    try {
      run.run();
    } finally {
      logger.removeHandler(capture);
    }
    return logged;
  }

  /**
   * An admin agent started in its slot, whose daemon stays live, then released, its item VERIFIED
   * and idle: what the sweep cleans up. {@code script} runs before the item closes, so no
   * background pass reaches the agent unscripted.
   */
  private String sweepable(String workId, Consumer<String> script) {
    AgentService.Dispatch dispatched = dispatch(workId, true, null);
    String agentId = dispatched.agent().agentId();
    liveness.markLive(dispatched.agent().workspaceRowId());
    service.reconcile();
    script.accept(agentId);
    releaseWrapperOf(agentId);
    service.markEntity(workId, new EntityFacts(null, "VERIFIED", false), null, null);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                agents.findById(UUID.fromString(agentId)).lastActivityAt =
                    Instant.now().minusSeconds(3600));
    return agentId;
  }

  @Test
  void anAgentWhoseRemovalWasNeverConfirmedIsRemovedOnceItsDaemonNoLongerKnowsIt() {
    // qits-1233 (qits-1229's agent): the daemon removed the agent but its OK never arrived, and
    // every later cleanup check answered 404 — which read as "no answer", so the sweep stalled.
    // Captured from the start: a background pass kicked by the item's VERIFIED may sweep first.
    List<String> made = new ArrayList<>();
    List<String> logged =
        logsOf(
            () -> {
              made.add(
                  sweepable(
                      "w-lost", id -> daemon.removesAnswer(id, AgentDaemon.Outcome.UNREACHABLE)));
              service.cleanUp();
              service.cleanUp();
            });
    String agentId = made.get(0);
    Long slot = row(agentId).workspaceId;
    try {
      assertEquals(AgentState.OBSOLETE, row(agentId).state, "no answer to the remove: it stays");
      // A background pass may also have logged an earlier skip (not idle yet); this one is the stall.
      String stall =
          "Cleanup leaves agent " + agentId + " for now: its removal was answered UNREACHABLE";
      assertEquals(
          1,
          logged.stream().filter(stall::equals).count(),
          "the stall says why, once over two passes: " + logged);

      daemon.forget(agentId);
      service.cleanUp();

      assertEquals(AgentState.REMOVED, row(agentId).state);
      assertNull(row(agentId).commissionedTokenId, "the credential went with it");
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aPersonsDiscardOfAnAgentItsDaemonForgotNeedsNoForce() {
    AgentService.Dispatch dispatched = dispatch("w-forgotten", true, null);
    String agentId = dispatched.agent().agentId();
    daemon.forget(agentId);

    AgentDto discarded = service.discard(UUID.fromString(agentId), false);

    assertEquals(AgentState.REMOVED, discarded.state());
    assertFalse(
        daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")),
        "nothing is left to remove");
  }

  @Test
  void aPersonsDiscardNamesTheDiscardingCallerOnTheAnnouncedRemoval() {
    // qits-1694: the discard door's caller is threaded onto the published AgentRemoved, so a
    // consumer can tell who pressed discard. Every other removal path names nobody.
    AgentService.Dispatch dispatched = dispatch("w-discard-by", true, null);
    String agentId = dispatched.agent().agentId();
    daemon.forget(agentId);

    AgentDto discarded = service.discard(UUID.fromString(agentId), false, "person@example.com");

    assertEquals(AgentState.REMOVED, discarded.state());
    AgentRemoved event =
        announced.of(AgentRemoved.class, e -> e.agentId().equals(agentId)).get(0);
    assertEquals(AgentRemoved.DISCARDED, event.reason());
    assertEquals("person@example.com", event.discardedBy());
  }

  @Test
  void aPersonsDiscardWithNoCallerNamedLeavesDiscardedByNull() {
    AgentService.Dispatch dispatched = dispatch("w-discard-unknown", true, null);
    String agentId = dispatched.agent().agentId();
    daemon.forget(agentId);

    service.discard(UUID.fromString(agentId), false);

    AgentRemoved event =
        announced.of(AgentRemoved.class, e -> e.agentId().equals(agentId)).get(0);
    assertNull(event.discardedBy());
  }

  @Test
  void anAgentBusyInTheBackgroundIsNeitherRemovedNorPrompted() {
    // qits-1233 (qits-1212's agent): a background verify task ran after the main turn's Stop, and
    // the sweep removed the agent mid tool call — clean, idle by its last frame, and not BUSY.
    String agentId =
        sweepable(
            "w-busy",
            id ->
                daemon.leftover(
                    id, new AgentDaemon.CleanupCheck(false, List.of("wrapper"), List.of(), true)));
    Long slot = row(agentId).workspaceId;
    try {
      service.cleanUp();

      AgentWorktree left = row(agentId);
      assertEquals(AgentState.OBSOLETE, left.state);
      assertNull(left.cleanupPromptedAt, "no cleanup prompt typed into a working agent");
      assertNull(left.pendingText);
      assertFalse(
          daemon.callsFor(agentId).stream().anyMatch(c -> c.startsWith("remove ")),
          "no removal while it works");

      // Done, and clean: removed on the next sweep.
      daemon.leftover(agentId, new AgentDaemon.CleanupCheck(true, List.of(), List.of()));
      service.cleanUp();
      assertEquals(AgentState.REMOVED, row(agentId).state);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aRemovalRefusedBecauseTheAgentWentBusyIsNoLeftoverWork() {
    // The check said clean, then a background task started: the daemon refuses the removal with
    // a check that says busy, which is no reason to prompt the agent.
    String agentId =
        sweepable("w-went-busy", id -> daemon.removesAnswer(id, AgentDaemon.Outcome.BUSY));
    Long slot = row(agentId).workspaceId;
    try {
      service.cleanUp();

      AgentWorktree left = row(agentId);
      assertEquals(AgentState.OBSOLETE, left.state);
      assertNull(left.cleanupPromptedAt);
      assertNull(left.pendingText);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aTurnTypedIntoAWaitingAgentTellsQitsProjectsItNoLongerWaitsOnceItsPromptIsSubmitted() {
    // qits-1198: the agent waited, a phase turn was typed into it, and qits-projects kept it
    // blocked while it worked. qits-1511: the typing itself says nothing and leaves waitingSince;
    // the BUSY frame of the turn's UserPromptSubmit is the flip, and that flip is relayed.
    String workId = uniqueWorkId("w-blocked");
    AgentService.Dispatch dispatched = dispatch(workId, true, null);
    String agentId = dispatched.agent().agentId();
    Long slot = dispatched.agent().workspaceRowId();
    liveness.markLive(slot);
    try {
      service.reconcile();
      service.onActivity(row(agentId).workspaceId, agentId, Boolean.TRUE, "s-1", "Stop", System.currentTimeMillis());
      Instant waitingSince = row(agentId).waitingSince;
      assertNotNull(waitingSince);

      service.deliver(workId, "implement it", false);
      service.reconcile();
      assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " implement it"));
      AgentWorktree typed = row(agentId);
      assertNull(typed.pendingText, "said");
      assertEquals(waitingSince, typed.waitingSince, "typing does not clear waitingSince");
      assertTrue(typed.lastActivityAt.isAfter(waitingSince), "the typing restarts the quiet clock");
      List<FakeAgentWaitingReporter.Report> beforeFrame = reporter.reportsFor(workId);
      assertTrue(beforeFrame.get(beforeFrame.size() - 1).waiting(), "nothing relayed on typing");

      service.onActivity(row(agentId).workspaceId, agentId, Boolean.FALSE, "s-1", "UserPromptSubmit", System.currentTimeMillis());
      assertNull(row(agentId).waitingSince, "the BUSY frame clears it");

      List<FakeAgentWaitingReporter.Report> reports = reporter.reportsFor(workId);
      FakeAgentWaitingReporter.Report last = reports.get(reports.size() - 1);
      assertFalse(last.waiting(), "the last word qits-projects heard");
      assertEquals("UserPromptSubmit", last.cause());
    } finally {
      liveness.markDead(slot);
    }
  }

  /** A work item id no other test (or earlier run of this one) reported on. */
  private static String uniqueWorkId(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private List<FakeAgentWaitingReporter.Report> reportsWithCause(String workId, String cause) {
    return reporter.reportsFor(workId).stream().filter(r -> cause.equals(r.cause())).toList();
  }

  private void setWaiting(String agentId, String sessionId) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(UUID.fromString(agentId));
              row.waitingSince = Instant.now();
              row.sessionId = sessionId;
            });
  }

  @Test
  void discardingAWaitingAgentTellsQitsProjectsItNoLongerWaitsOnce() {
    // qits-1274: a REMOVED agent's frames are ignored, so its wait kept the item blocked for good.
    String workId = uniqueWorkId("w-removed-waiting");
    String agentId = dispatch(workId, false, null).agent().agentId();
    service.onActivity(
        row(agentId).workspaceId, agentId, Boolean.TRUE, "s-rm", "Stop", System.currentTimeMillis());
    assertNotNull(row(agentId).waitingSince);

    service.discard(UUID.fromString(agentId), true);

    List<FakeAgentWaitingReporter.Report> removed = reportsWithCause(workId, AgentService.CAUSE_REMOVED);
    assertEquals(1, removed.size(), removed.toString());
    assertFalse(removed.get(0).waiting());
    assertEquals("s-rm", removed.get(0).sessionId());
    assertNull(row(agentId).waitingSince);
    List<FakeAgentWaitingReporter.Report> all = reporter.reportsFor(workId);
    assertEquals(AgentService.CAUSE_REMOVED, all.get(all.size() - 1).cause(), "the last word");

    int before = reporter.reportsFor(workId).size();
    service.discard(UUID.fromString(agentId), true);
    assertEquals(before, reporter.reportsFor(workId).size(), "a second discard says nothing");
  }

  @Test
  void discardingAnAgentThatDoesNotWaitReportsNothing() {
    String workId = uniqueWorkId("w-removed-idle");
    String agentId = dispatch(workId, false, null).agent().agentId();
    int before = reporter.reportsFor(workId).size();

    service.discard(UUID.fromString(agentId), true);

    assertEquals(before, reporter.reportsFor(workId).size());
    assertTrue(reportsWithCause(workId, AgentService.CAUSE_REMOVED).isEmpty());
  }

  @Test
  void removingAWaitingObsoleteAgentLeavesTheCurrentAgentsWaitStanding() {
    // The cleanup of an OBSOLETE agent must not clear the wait of the agent working the item now.
    String workId = uniqueWorkId("w-removed-other");
    String obsoleteId = dispatch(workId, false, null).agent().agentId();
    releaseWrapperOf(obsoleteId);
    String activeId =
        service
            .dispatch(
                new AgentService.AgentRequest(
                    repoId,
                    "epic/" + workId,
                    workId,
                    workId,
                    null,
                    workId,
                    false,
                    null,
                    "go",
                    new EntityFacts("A title", "REFINED", false)))
            .agent()
            .agentId();
    assertNotEquals(obsoleteId, activeId);
    setWaiting(obsoleteId, "s-old");
    setWaiting(activeId, "s-new");

    service.discard(UUID.fromString(obsoleteId), true);

    assertEquals(AgentState.REMOVED, row(obsoleteId).state);
    assertTrue(reportsWithCause(workId, AgentService.CAUSE_REMOVED).isEmpty());
    assertNotNull(row(activeId).waitingSince, "the current agent still waits");

    service.discard(UUID.fromString(activeId), true);
    List<FakeAgentWaitingReporter.Report> removed = reportsWithCause(workId, AgentService.CAUSE_REMOVED);
    assertEquals(1, removed.size(), "the last waiting agent going ends the wait");
    assertEquals("s-new", removed.get(0).sessionId());
  }

  @Test
  void aFreshDispatchTellsQitsProjectsTheItemsAgentDoesNotWaitAndARepressSaysNothing() {
    // qits-1274: a new agent inherited the wait of the item's previous one.
    String workId = uniqueWorkId("w-dispatched");
    AgentService.Dispatch first = dispatch(workId, false, null);
    assertTrue(first.fresh());

    List<FakeAgentWaitingReporter.Report> reports = reporter.reportsFor(workId);
    assertEquals(1, reports.size(), reports.toString());
    assertFalse(reports.get(0).waiting());
    assertEquals(AgentService.CAUSE_DISPATCHED, reports.get(0).cause());
    assertNull(reports.get(0).waitingOn());

    AgentService.Dispatch again = dispatch(workId, false, null);
    assertFalse(again.fresh());
    assertEquals(1, reporter.reportsFor(workId).size(), "a re-press reports nothing more");
  }

  @Test
  void aPushReportedWhileQitsProjectsDoesNotAnswerIsRecordedOnALaterPass() {
    // qits-168: the push of qits-ci-service came while the name lookup failed, and was dropped.
    AgentService.Dispatch dispatched = dispatch("w-push", true, null);
    UUID id = UUID.fromString(dispatched.agent().agentId());
    String wrapperName = FakeRepositoryLookup.nameOf(repoId);
    try {
      repositories.findOutage(true);
      service.onBranchPushed(id.toString(), wrapperName, "ticket/w-push", "abc");
      assertTrue(QuarkusTransaction.requiringNew().call(() -> branches.findByAgent(id)).isEmpty());
    } finally {
      repositories.findOutage(false);
    }

    service.reconcile();

    assertEquals(
        List.of(id),
        QuarkusTransaction.requiringNew().call(() -> branches.agentsOn(repoId, "ticket/w-push")));
  }

  @Test
  void anActivityFrameStoresTheSessionAndTheWaitingFlip() {
    AgentService.Dispatch dispatched = dispatch("w-activity", false, null);
    String agentId = dispatched.agent().agentId();

    service.onActivity(row(agentId).workspaceId, agentId, Boolean.TRUE, "s-9", "Stop", System.currentTimeMillis());
    AgentWorktree waiting = row(agentId);
    assertEquals("s-9", waiting.sessionId);
    assertNotNull(waiting.waitingSince);

    service.onActivity(row(agentId).workspaceId, agentId, Boolean.FALSE, null, "UserPromptSubmit", System.currentTimeMillis());
    assertNull(row(agentId).waitingSince);
  }

  // --- a harness the platform ended, and one that died unasked (qits-2809) ------------------------

  private List<FakeAgentWaitingReporter.Report> waitingTrueOf(String workId) {
    return reporter.reportsFor(workId).stream().filter(FakeAgentWaitingReporter.Report::waiting).toList();
  }

  /**
   * qits-2809: a stop writes STOPPED before the daemon ends the harness, whose SessionEnd hook then
   * reads as "ended its turn with nothing in flight": on a STOPPED or YIELDED row that frame is no
   * person's wait, so nothing is set and nothing is relayed.
   */
  @ParameterizedTest
  @ValueSource(strings = {"STOPPED", "YIELDED"})
  void aSessionEndFrameOfAStoppedOrYieldedAgentIsNoWait(String runState) {
    Long slot = runnerSlot();
    UUID id = agentIn(slot, false, AgentRunState.valueOf(runState));
    String workId = row(id.toString()).workId;

    service.onActivity(slot, id.toString(), Boolean.TRUE, "s-1", "SessionEnd", System.currentTimeMillis());

    assertNull(row(id.toString()).waitingSince, "a harness the platform ended waits for nobody");
    assertTrue(waitingTrueOf(workId).isEmpty(), "no waiting=true relayed");
    assertEquals("s-1", row(id.toString()).sessionId, "the session is still stored");
  }

  @ParameterizedTest
  @ValueSource(strings = {"Killed", "OomKilled", "KILLED", "OOM_KILLED"})
  void aKilledFrameOfAStoppedAgentRelaysNothing(String cause) {
    Long slot = runnerSlot();
    UUID id = agentIn(slot, false, AgentRunState.STOPPED);
    String workId = row(id.toString()).workId;

    service.onActivity(slot, id.toString(), Boolean.TRUE, "s-1", cause, System.currentTimeMillis());

    assertNull(row(id.toString()).waitingSince);
    assertTrue(reporter.reportsFor(workId).isEmpty(), "nothing relayed");
  }

  /** qits-2809: the real case stays as it was — a RUNNING agent's Stop with nothing in flight waits. */
  @Test
  void aStopFrameOfARunningAgentStillWaitsForAPerson() {
    Long slot = runnerSlot();
    UUID id = agentIn(slot, false, AgentRunState.RUNNING);
    String workId = row(id.toString()).workId;

    service.onActivity(slot, id.toString(), Boolean.TRUE, "s-1", "Stop", System.currentTimeMillis());

    assertNotNull(row(id.toString()).waitingSince);
    assertEquals(1, waitingTrueOf(workId).size());
  }

  /** A dispatched admin agent, started in its live slot: what a harness exit lands on. */
  private String startedAgent(String prefix) {
    AgentService.Dispatch dispatched = dispatch(uniqueWorkId(prefix), true, "go");
    String agentId = dispatched.agent().agentId();
    liveness.markLive(dispatched.agent().workspaceRowId());
    service.reconcile();
    assertTrue(service.isStarted(UUID.fromString(agentId)));
    return agentId;
  }

  private void exited(String agentId, String stoppedBy, Integer exitCode) {
    service.onHarnessExited(
        row(agentId).workspaceId,
        agentId,
        "cmd-" + UUID.randomUUID(),
        "EXITED",
        exitCode,
        stoppedBy,
        System.currentTimeMillis(),
        null,
        null);
  }

  /**
   * qits-2809: a RUNNING agent's harness KILLED unasked is put back as a restart puts a stopped
   * one — YIELDED, its wait cleared and relayed over — and the next pass starts it on its session.
   */
  @Test
  void aKilledHarnessOfARunningAgentIsResumedOnItsSession() {
    String agentId = startedAgent("w-killed");
    Long slot = row(agentId).workspaceId;
    try {
      String workId = row(agentId).workId;
      String session = "session-" + agentId;
      setWaiting(agentId, session);
      long starts = startsOf(agentId);

      exited(agentId, AgentHarnessExited.KILLED, 137);

      AgentWorktree after = row(agentId);
      assertEquals(AgentRunState.YIELDED, after.runState);
      assertNull(after.waitingSince, "its wait died with the harness");
      assertFalse(service.isStarted(UUID.fromString(agentId)));
      List<FakeAgentWaitingReporter.Report> reports = reporter.reportsFor(workId);
      FakeAgentWaitingReporter.Report last = reports.get(reports.size() - 1);
      assertFalse(last.waiting(), "relayed as no longer waiting");
      assertEquals(AgentService.CAUSE_HARNESS_DIED, last.cause());

      service.reconcile();
      assertEquals(starts + 1, startsOf(agentId), "started again");
      assertEquals(session, lastStartOf(agentId).sessionId(), "on its session");
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aHarnessThatEndedCleanlyIsNotResumedButOneThatFailedIs() {
    String agentId = startedAgent("w-self");
    Long slot = row(agentId).workspaceId;
    try {
      exited(agentId, AgentHarnessExited.SELF, 0);
      assertEquals(AgentRunState.RUNNING, row(agentId).runState, "exit 0: nothing to resume");
      exited(agentId, AgentHarnessExited.SELF, null);
      assertEquals(AgentRunState.RUNNING, row(agentId).runState, "no exit code: nothing to resume");

      exited(agentId, AgentHarnessExited.SELF, 1);
      assertEquals(AgentRunState.YIELDED, row(agentId).runState, "exit 1 died unasked");
    } finally {
      liveness.markDead(slot);
    }
  }

  /** qits-2809's anti-loop: the same session dying unasked twice within the window is left be. */
  @Test
  void aSecondUnaskedExitOfTheSameSessionWithinTheWindowIsNotResumed() {
    String agentId = startedAgent("w-twice");
    Long slot = row(agentId).workspaceId;
    try {
      exited(agentId, AgentHarnessExited.KILLED, 137);
      assertEquals(AgentRunState.YIELDED, row(agentId).runState);
      service.reconcile();
      setRunState(agentId, AgentRunState.RUNNING);

      List<String> logs = logsOf(() -> exited(agentId, AgentHarnessExited.KILLED, 137));

      assertEquals(AgentRunState.RUNNING, row(agentId).runState, "not put back a second time");
      assertTrue(
          logs.stream().anyMatch(l -> l.contains("died unasked again")),
          "a WARN says why: " + logs);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aStoppedAgentStaysStoppedAndADaemonYieldNeverResumes() {
    String agentId = startedAgent("w-stopped-exit");
    Long slot = row(agentId).workspaceId;
    try {
      exited(agentId, AgentHarnessExited.DAEMON_YIELD, 143);
      assertEquals(AgentRunState.RUNNING, row(agentId).runState, "the daemon ended it: no resume");
      exited(agentId, AgentHarnessExited.DAEMON_REMOVE, 143);
      assertEquals(AgentRunState.RUNNING, row(agentId).runState);

      service.stop(UUID.fromString(agentId), "alice");
      exited(agentId, AgentHarnessExited.KILLED, 137);
      assertEquals(AgentRunState.STOPPED, row(agentId).runState, "a stop stays a stop");
    } finally {
      liveness.markDead(slot);
    }
  }

  // --- target capacity (qits-1228, epic qits-1481) ------------------------------------------------
  // A new regular workspace is asked for only while no TARGET row of this service waits QUEUED for
  // a slot. The suite shares one database, so each test first stops every other test's waiting row,
  // then queues its agents ahead of any other test's leftovers.

  /**
   * No TARGET row anywhere waits: the leftovers of other tests, and this test's own waiting row,
   * are stopped, not counted. Called before the test queues its agents: any pass after it may
   * place them.
   */
  private void noLeaseWaits() {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                workspaces
                    .list(
                        "status = ?1 and placement = ?2 and runtimeStatus = ?3 and leaseId is not"
                            + " null",
                        WorkspaceStatus.ACTIVE,
                        WorkspacePlacement.TARGET,
                        WorkspaceRuntimeStatus.QUEUED)
                    .forEach(w -> w.runtimeStatus = WorkspaceRuntimeStatus.STOPPED));
  }

  /** An old-model TARGET row on a branch of this test's wrapper: never a slot an agent takes. */
  private void branchRow(WorkspaceRuntimeStatus runtimeStatus) {
    QuarkusTransaction.requiringNew().run(() -> persistBranchRow(runtimeStatus));
  }

  private void persistBranchRow(WorkspaceRuntimeStatus runtimeStatus) {
    Workspace row = new Workspace();
    row.repositoryId = repoId;
    row.workspaceId = "ws-" + UUID.randomUUID().toString().substring(0, 8);
    row.branch = "ticket/old-" + UUID.randomUUID().toString().substring(0, 8);
    row.status = WorkspaceStatus.ACTIVE;
    row.runtimeStatus = runtimeStatus;
    row.placement = WorkspacePlacement.TARGET;
    if (runtimeStatus == WorkspaceRuntimeStatus.QUEUED) {
      // QUEUED for a slot: its lease waits (a QUEUED row with no lease waits for a node instead).
      row.leaseId = UUID.randomUUID();
    }
    workspaces.persist(row);
  }

  /** A queued regular agent ahead of any other test's leftovers: the queue is oldest first. */
  private UUID queuedFirst() {
    UUID id =
        agentIn(
            null, false, AgentRunState.QUEUED, Instant.EPOCH.plusSeconds(createdAgents.size()));
    createdAgents.add(id);
    return id;
  }

  /** This test's slot workspaces: the rows a pass created. */
  private List<Workspace> slots() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                workspaces.findActiveByRepositoryId(repoId).stream()
                    .filter(w -> w.branch == null)
                    .toList());
  }

  @Test
  void aStoppedTargetRowHoldsNoSlotAndAQueuedAgentGetsOneThatAsksForALease() {
    noLeaseWaits();
    branchRow(WorkspaceRuntimeStatus.STOPPED);
    UUID queued = queuedFirst();

    service.placeQueued();

    AgentWorktree placed = row(queued.toString());
    assertEquals(AgentRunState.RUNNING, placed.runState, "the stopped row waits for nothing");
    Workspace slot = workspace(placed.workspaceId);
    assertEquals(WorkspacePlacement.TARGET, slot.placement);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, slot.runtimeStatus);
    assertNotNull(slot.leaseId, "its create asked for a lease");
    assertEquals(FakeTargetPlacement.WAITING, slot.runtimeError, "and shows why it waits");
    AgentDto agent = service.get(queued);
    assertEquals(AgentPhase.QUEUED, agent.phase(), "its slot's lease waits");
    assertEquals(
        AgentSlot.QUEUED, agent.slot(), "placed RUNNING, but its workspace's lease waits (qits-2573)");
    assertEquals(
        FakeTargetPlacement.WAITING, agent.phaseDetail(), "and the agent says why (qits-2515)");
  }

  @Test
  void aWaitingLeaseKeepsAnAgentQueuedAndTheWaitIsLoggedOnce() {
    List<String> logged = new CopyOnWriteArrayList<>();
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            logged.add(
                record.getParameters() == null
                    ? record.getMessage()
                    : String.format(record.getMessage(), record.getParameters()));
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    // Attached before the agent exists: the scheduler's own pass may be the one that logs.
    java.util.logging.Logger logger =
        java.util.logging.Logger.getLogger(AgentService.class.getName());
    logger.addHandler(capture);
    UUID queued;
    try {
      queued = queuedFirst();

      service.placeQueued();
      service.placeQueued();
    } finally {
      logger.removeHandler(capture);
    }

    List<String> waits =
        logged.stream().filter(m -> m.startsWith("Agent " + queued + " stays queued")).toList();
    assertEquals(AgentRunState.QUEUED, row(queued.toString()).runState);
    assertTrue(slots().isEmpty(), "no slot is asked for while a lease waits");
    assertEquals(1, waits.size(), "logged once over two passes: " + waits);
    assertTrue(
        waits
            .get(0)
            .matches(
                ".* stays queued for a workspace slot: \\d+ workspace\\(s\\) of this service"
                    + " wait for one already"),
        waits.get(0));
  }

  @Test
  void aWaitingSlotIsCountedSoOnePassCreatesOneSlotForTwoAgents() {
    noLeaseWaits();
    UUID first = queuedFirst();
    UUID second = queuedFirst();

    service.placeQueued();

    List<Workspace> created = slots();
    assertEquals(1, created.size(), "the first slot is QUEUED and counted before the second agent");
    assertEquals(WorkspaceRuntimeStatus.QUEUED, created.get(0).runtimeStatus);
    assertEquals(created.get(0).id, row(first.toString()).workspaceId);
    assertEquals(AgentRunState.QUEUED, row(second.toString()).runState);
  }

  // --- the idle nudge (qits-1460) -----------------------------------------------------------------

  private static final Duration NUDGE_AFTER = Duration.ofMinutes(20);

  private static final String NUDGE_OPENING = "You ended your turn with no open wait and no block on";

  /** A dispatched admin agent, started on a live daemon with its instruction, quiet for {@code quiet}. */
  private String quietAgent(String workId, Duration quiet) {
    AgentService.Dispatch dispatched = dispatch(workId, true, "the phase");
    String agentId = dispatched.agent().agentId();
    liveness.markLive(dispatched.agent().workspaceRowId());
    service.reconcile();
    assertTrue(service.isStarted(UUID.fromString(agentId)));
    assertNull(row(agentId).pendingText, "the instruction was handed over");
    // dispatch() says REFINED, which is between phases; a quiet agent mid-phase is the subject.
    service.markEntity(workId, new EntityFacts(null, "IMPLEMENTING", false), null, null);
    endedItsTurn(agentId, quiet);
    return agentId;
  }

  /** The agent's turn ended {@code ago}, and no frame came since. */
  private void endedItsTurn(String agentId, Duration ago) {
    Instant at = Instant.now().minus(ago);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(UUID.fromString(agentId));
              row.waitingSince = at;
              row.lastActivityAt = at;
            });
  }

  private long nudgeTurns(String agentId) {
    return daemon.callsFor(agentId).stream()
        .filter(c -> c.startsWith("turn ") && c.contains(NUDGE_OPENING))
        .count();
  }

  private List<AgentNudged> nudgesOf(String agentId) {
    return announced.of(AgentNudged.class, e -> e.agentId().equals(agentId));
  }

  private void assertNotNudged(String agentId) {
    service.nudgeIdle(NUDGE_AFTER, 1);
    assertEquals(0, row(agentId).nudgeCount);
    assertNull(row(agentId).nudgedAt);
    assertEquals(List.of(), nudgesOf(agentId));
  }

  @Test
  void aQuietDispatchedAgentIsNudgedExactlyOnce() {
    String agentId = quietAgent("w-nudge-once", NUDGE_AFTER.plusMinutes(1));
    Long slot = row(agentId).workspaceId;
    try {
      service.nudgeIdle(NUDGE_AFTER, 1);

      AgentWorktree nudged = row(agentId);
      assertEquals(AgentService.nudgeText("w-nudge-once"), nudged.pendingText);
      assertTrue(nudged.pendingText.contains("w-nudge-once"));
      assertEquals(1, nudged.nudgeCount);
      assertNotNull(nudged.nudgedAt);
      AgentNudged event = nudgesOf(agentId).get(0);
      assertEquals("w-nudge-once", event.workId());
      assertEquals(slot.toString(), event.workspaceId());
      assertEquals(1, event.nudgeCount());
      assertEquals(AgentNudged.IDLE, event.reason());

      service.reconcile();
      assertEquals(1, nudgeTurns(agentId), daemon.callsFor(agentId).toString());
      assertNull(row(agentId).pendingText, "said");
      assertEquals(1, row(agentId).nudgeCount, "its own delivery does not reset the count");

      // A second sweep finds nothing: the delivery restarted the quiet clock, and the limit is
      // reached. waitingSince stays until a BUSY frame (qits-1511).
      assertNotNull(row(agentId).waitingSince);
      service.nudgeIdle(NUDGE_AFTER, 1);
      // It answers the nudge with nothing: a new Stop, and another quiet period.
      service.onActivity(
          slot, agentId, Boolean.TRUE, "s-1", "Stop", System.currentTimeMillis());
      endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(5));
      service.nudgeIdle(NUDGE_AFTER, 1);
      service.reconcile();

      assertEquals(1, nudgeTurns(agentId), "no second nudge");
      assertEquals(1, nudgesOf(agentId).size());
      assertNull(row(agentId).pendingText);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void threeNudgesInARowEachWaitTwiceAsLongThenNone() {
    // qits-1511: with the defaults, 20, 40 and 80 minutes of quiet, then no fourth.
    String agentId = quietAgent("w-nudge-thrice", NUDGE_AFTER.minusMinutes(1));
    Long slot = row(agentId).workspaceId;
    try {
      int[] minutes = {20, 40, 80};
      for (int k = 1; k <= 3; k++) {
        Duration needed = Duration.ofMinutes(minutes[k - 1]);
        assertEquals(needed, AgentService.quietNeeded(NUDGE_AFTER, k - 1));
        endedItsTurn(agentId, needed.minusMinutes(1));
        service.nudgeIdle(NUDGE_AFTER, 3);
        assertEquals(k - 1, row(agentId).nudgeCount, "not yet: nudge " + k + " needs " + needed);

        endedItsTurn(agentId, needed.plusMinutes(1));
        service.nudgeIdle(NUDGE_AFTER, 3);
        assertEquals(k, row(agentId).nudgeCount, "nudge " + k + " after " + needed);
        assertEquals(k, nudgesOf(agentId).get(k - 1).nudgeCount());
        service.reconcile();
        assertEquals(k, nudgeTurns(agentId), daemon.callsFor(agentId).toString());
      }

      endedItsTurn(agentId, Duration.ofDays(2));
      service.nudgeIdle(NUDGE_AFTER, 3);
      service.reconcile();
      assertEquals(3, row(agentId).nudgeCount, "the limit");
      assertEquals(3, nudgeTurns(agentId), "no fourth nudge");
      assertEquals(3, nudgesOf(agentId).size());
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aDeliveryResetsTheCountSoALaterQuietPeriodIsNudgedAgain() {
    String agentId = quietAgent("w-nudge-delivery", NUDGE_AFTER.plusMinutes(1));
    Long slot = row(agentId).workspaceId;
    try {
      service.nudgeIdle(NUDGE_AFTER, 1);
      service.reconcile();
      assertEquals(1, nudgeTurns(agentId));

      service.deliver("w-nudge-delivery", "next phase", false);
      assertEquals(0, row(agentId).nudgeCount, "a delivery is a turn that is not a nudge");
      service.reconcile();
      endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));

      service.nudgeIdle(NUDGE_AFTER, 1);
      service.reconcile();
      assertEquals(2, nudgeTurns(agentId), daemon.callsFor(agentId).toString());
      assertEquals(1, row(agentId).nudgeCount);
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aWaitsWakeResetsTheCountSoALaterQuietPeriodIsNudgedAgain() {
    String agentId = quietAgent("w-nudge-wake", NUDGE_AFTER.plusMinutes(1));
    UUID id = UUID.fromString(agentId);
    Long slot = row(agentId).workspaceId;
    try {
      service.nudgeIdle(NUDGE_AFTER, 1);
      service.reconcile();
      assertEquals(1, nudgeTurns(agentId));

      waits.create(id, "ci run 7", EventSelection.of("BuildStatusChanged"), null);
      assertEquals(0, row(agentId).nudgeCount, "declaring a wait starts the count again");
      // Isolate the wake: as if the nudges ran out after the wait was declared.
      QuarkusTransaction.requiringNew().run(() -> agents.findById(id).nudgeCount = 1);
      endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));
      assertNotNudgedWithAnOpenWait(agentId);

      assertEquals(1, waits.onEvent("ev-nudge", "BuildStatusChanged", Instant.now(), "{}"));
      assertEquals(0, row(agentId).nudgeCount, "a wake is a turn that is not a nudge");
      service.reconcile();
      endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));

      service.nudgeIdle(NUDGE_AFTER, 1);
      service.reconcile();
      assertEquals(2, nudgeTurns(agentId), daemon.callsFor(agentId).toString());
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aTurnTheHarnessSwallowedLeavesTheAgentNudgeableOnceQuietAgain() {
    // qits-1511: the turn was typed into a permission dialog; no UserPromptSubmit, no Stop.
    String agentId = quietAgent("w-nudge-swallowed", NUDGE_AFTER.plusMinutes(1));
    Long slot = row(agentId).workspaceId;
    try {
      service.deliver("w-nudge-swallowed", "next step", false);
      service.reconcile();
      assertTrue(daemon.callsFor(agentId).contains("turn " + slot + " " + agentId + " next step"));
      assertNotNull(row(agentId).waitingSince, "still waiting: no BUSY frame came");

      service.nudgeIdle(NUDGE_AFTER, 1);
      assertEquals(0, row(agentId).nudgeCount, "the typing restarted the quiet clock");

      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  agents.findById(UUID.fromString(agentId)).lastActivityAt =
                      Instant.now().minus(NUDGE_AFTER.plusMinutes(1)));
      service.nudgeIdle(NUDGE_AFTER, 1);
      assertEquals(1, row(agentId).nudgeCount);
      assertEquals(AgentService.nudgeText("w-nudge-swallowed"), row(agentId).pendingText);
    } finally {
      liveness.markDead(slot);
    }
  }

  private void assertNotNudgedWithAnOpenWait(String agentId) {
    int before = nudgesOf(agentId).size();
    service.nudgeIdle(NUDGE_AFTER, 5);
    assertEquals(before, nudgesOf(agentId).size(), "an open wait is never nudged");
  }

  @Test
  void anAgentWithAnOpenWaitIsNotNudged() {
    String agentId = quietAgent("w-nudge-wait", Duration.ZERO);
    liveness.markDead(row(agentId).workspaceId);
    waits.create(UUID.fromString(agentId), "ci run 8", EventSelection.of("BuildStatusChanged"), null);
    endedItsTurn(agentId, NUDGE_AFTER.plusHours(1));
    assertNotNudged(agentId);
  }

  @Test
  void anExplicitBlockExemptsTheAgentAndTheDerivedWaitingBlockDoesNot() {
    String explicit = quietAgent("w-nudge-explicit", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(explicit).workspaceId);
    service.markBlocked("w-nudge-explicit", true, "EXPLICIT", null);
    endedItsTurn(explicit, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(explicit);

    service.markBlocked("w-nudge-explicit", true, "BOTH", null);
    assertNotNudged(explicit);

    String derived = quietAgent("w-nudge-derived", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(derived).workspaceId);
    service.markBlocked("w-nudge-derived", true, "AGENT_WAITING", null);
    endedItsTurn(derived, NUDGE_AFTER.plusMinutes(1));
    service.nudgeIdle(NUDGE_AFTER, 1);
    assertEquals(1, row(derived).nudgeCount, "the stalled agent's own derived block is no reason");
  }

  /** The agent's own token subject, given one if the fixture minted none. */
  private String subjectOf(String agentId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              AgentWorktree row = agents.findById(UUID.fromString(agentId));
              if (row.commissionedTokenSubject == null) {
                row.commissionedTokenSubject = "tok-workspace-agent-" + agentId;
              }
              return row.commissionedTokenSubject;
            });
  }

  @Test
  void anAgentThatBlockedItsOwnItemWithNoWaitIsNudgedToDeclareOne() {
    // qits-1511: it called work_block on a release request it could have waited on, and sat idle.
    String agentId = quietAgent("w-nudge-self", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(agentId).workspaceId);
    String self = subjectOf(agentId);
    service.markBlocked("w-nudge-self", true, "EXPLICIT", self);
    assertEquals(self, row(agentId).blockAuthor);
    endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));

    service.nudgeIdle(NUDGE_AFTER, 3);

    AgentWorktree nudged = row(agentId);
    assertEquals(1, nudged.nudgeCount);
    assertEquals(AgentService.selfBlockedNudgeText("w-nudge-self"), nudged.pendingText);
    assertTrue(nudged.pendingText.startsWith("You blocked w-nudge-self yourself"), nudged.pendingText);
    assertEquals(AgentNudged.SELF_BLOCKED, nudgesOf(agentId).get(0).reason());

    // Same spacing as any nudge: the second needs twice the quiet.
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(UUID.fromString(agentId)).pendingText = null);
    endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));
    service.nudgeIdle(NUDGE_AFTER, 3);
    assertEquals(1, row(agentId).nudgeCount);
    endedItsTurn(agentId, NUDGE_AFTER.multipliedBy(2).plusMinutes(1));
    service.nudgeIdle(NUDGE_AFTER, 3);
    assertEquals(2, row(agentId).nudgeCount);
  }

  @Test
  void aBlockSetByAnybodyElseOrWithAnOpenWaitStillExemptsTheAgent() {
    String other = quietAgent("w-nudge-other", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(other).workspaceId);
    subjectOf(other);
    service.markBlocked("w-nudge-other", true, "EXPLICIT", "a-person");
    endedItsTurn(other, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(other);

    // BOTH is the agent's own derived-plus-explicit state, but the author names somebody else.
    String bothOther = quietAgent("w-nudge-both-other", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(bothOther).workspaceId);
    subjectOf(bothOther);
    service.markEntity(
        "w-nudge-both-other",
        new EntityFacts(null, "IMPLEMENTING", true),
        "BOTH",
        "a-person");
    endedItsTurn(bothOther, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(bothOther);

    String waiting = quietAgent("w-nudge-self-wait", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(waiting).workspaceId);
    service.markBlocked("w-nudge-self-wait", true, "EXPLICIT", subjectOf(waiting));
    waits.create(
        UUID.fromString(waiting), "release-request 9", EventSelection.of("ReleaseRequestStateChanged"), null);
    endedItsTurn(waiting, NUDGE_AFTER.plusHours(1));
    assertNotNudged(waiting);

    // A dispatch's facts name no author: its block reads as somebody else's.
    String unnamed = quietAgent("w-nudge-unnamed", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(unnamed).workspaceId);
    subjectOf(unnamed);
    service.markBlocked("w-nudge-unnamed", true, "EXPLICIT", null);
    endedItsTurn(unnamed, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(unnamed);
  }

  @Test
  void aSelfBlockedAgentIdlePastTheDebounceReadsBothAndIsStillNudged() {
    // qits-1511: qits-projects' AgentWaiting sweep re-announces the item once the derived
    // AGENT_WAITING block joins the agent's own explicit one, so a self-blocked idle agent's row
    // reads BOTH, not EXPLICIT, by the time nudgeIdle asks. BOTH must not read as somebody else's
    // block when the explicit block's own author is this agent.
    String agentId = quietAgent("w-nudge-self-both", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(agentId).workspaceId);
    String self = subjectOf(agentId);
    service.markBlocked("w-nudge-self-both", true, "BOTH", self);
    assertEquals(self, row(agentId).blockAuthor);
    endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));

    service.nudgeIdle(NUDGE_AFTER, 3);

    AgentWorktree nudged = row(agentId);
    assertEquals(1, nudged.nudgeCount);
    assertEquals(AgentService.selfBlockedNudgeText("w-nudge-self-both"), nudged.pendingText);
    assertEquals(AgentNudged.SELF_BLOCKED, nudgesOf(agentId).get(0).reason());
  }

  @Test
  void theMarksStoreTheBlockAuthorAndClearItWhenNoneIsNamed() {
    String agentId = quietAgent("w-block-author", NUDGE_AFTER.plusHours(1));
    liveness.markDead(row(agentId).workspaceId);

    service.markEntity(
        "w-block-author", new EntityFacts(null, "IMPLEMENTING", true), "EXPLICIT", " sub-1 ");
    assertEquals("sub-1", row(agentId).blockAuthor);
    assertEquals("EXPLICIT", row(agentId).blockSource);

    service.markBlocked("w-block-author", true, "BOTH", "sub-2");
    assertEquals("sub-2", row(agentId).blockAuthor);
    assertEquals("BOTH", row(agentId).blockSource);

    service.markBlocked("w-block-author", false, null, null);
    assertNull(row(agentId).blockAuthor);
    service.markEntity("w-block-author", new EntityFacts(null, "IMPLEMENTING", true), "EXPLICIT", "sub-3");
    service.markEntity("w-block-author", new EntityFacts(null, "IMPLEMENTING", false), null, null);
    assertNull(row(agentId).blockAuthor);
  }

  @Test
  void pendingTextIsNotNudged() {
    String agentId = quietAgent("w-nudge-pending", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(agentId).workspaceId);
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(UUID.fromString(agentId)).pendingText = "about to be said");
    assertNotNudged(agentId);
    assertEquals("about to be said", row(agentId).pendingText);
  }

  @Test
  void anAgentWhoseTurnHasNotEndedOrEndedLatelyIsNotNudged() {
    String working = quietAgent("w-nudge-working", NUDGE_AFTER.plusHours(1));
    liveness.markDead(row(working).workspaceId);
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(UUID.fromString(working)).waitingSince = null);
    assertNotNudged(working);

    String lately = quietAgent("w-nudge-lately", NUDGE_AFTER.minusMinutes(5));
    liveness.markDead(row(lately).workspaceId);
    assertNotNudged(lately);

    // A frame since the turn ended restarts the quiet clock.
    String framed = quietAgent("w-nudge-framed", NUDGE_AFTER.plusHours(1));
    liveness.markDead(row(framed).workspaceId);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                agents.findById(UUID.fromString(framed)).lastActivityAt =
                    Instant.now().minus(Duration.ofMinutes(1)));
    assertNotNudged(framed);
  }

  @Test
  void aClosedItemsAgentIsNotNudged() {
    String agentId = quietAgent("w-nudge-closed", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(agentId).workspaceId);
    service.markEntity("w-nudge-closed", new EntityFacts(null, "VERIFIED", false), null, null);
    endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(agentId);
  }

  @Test
  void anAgentBetweenPhasesIsNotNudgedAndOneMidPhaseIs() {
    String between = quietAgent("w-nudge-refined", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(between).workspaceId);
    service.markEntity("w-nudge-refined", new EntityFacts(null, "refined", false), null, null);
    endedItsTurn(between, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(between);

    String working = quietAgent("w-nudge-implementing", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(working).workspaceId);
    assertEquals("IMPLEMENTING", row(working).entityStatus);
    service.nudgeIdle(NUDGE_AFTER, 1);
    assertEquals(1, row(working).nudgeCount, "an agent mid-phase is nudged");
  }

  @Test
  void anObsoleteAgentIsNotNudged() {
    String agentId = quietAgent("w-nudge-obsolete", NUDGE_AFTER.plusMinutes(1));
    liveness.markDead(row(agentId).workspaceId);
    releaseWrapperOf(agentId);
    // Reopened, so its status alone would not exempt it: OBSOLETE does.
    QuarkusTransaction.requiringNew()
        .run(() -> agents.findById(UUID.fromString(agentId)).entityStatus = "IMPLEMENTING");
    endedItsTurn(agentId, NUDGE_AFTER.plusMinutes(1));
    assertNotNudged(agentId);
  }

  @Test
  void aQueuedAgentIsNotNudged() {
    AgentService.Dispatch queued = dispatch("w-nudge-queued", false, null);
    String agentId = queued.agent().agentId();
    assertEquals(AgentRunState.QUEUED, row(agentId).runState);
    endedItsTurn(agentId, NUDGE_AFTER.plusHours(1));
    assertNotNudged(agentId);
  }

  @Test
  void aYieldedAgentIsNudgedAndResumedToHearIt() {
    String agentId = quietAgent("w-nudge-yielded", NUDGE_AFTER.plusMinutes(1));
    Long slot = row(agentId).workspaceId;
    try {
      setRunState(agentId, AgentRunState.YIELDED);

      service.nudgeIdle(NUDGE_AFTER, 1);
      assertEquals(AgentService.nudgeText("w-nudge-yielded"), row(agentId).pendingText);
      service.reconcile();

      assertEquals(AgentRunState.RUNNING, row(agentId).runState, "resumed for the nudge");
      assertEquals(1, nudgeTurns(agentId), daemon.callsFor(agentId).toString());
    } finally {
      liveness.markDead(slot);
    }
  }

  @Test
  void aZeroQuietTimeSwitchesNudgingOff() {
    String agentId = quietAgent("w-nudge-off", NUDGE_AFTER.plusHours(1));
    liveness.markDead(row(agentId).workspaceId);
    service.nudgeIdle(Duration.ZERO, 1);
    service.nudgeIdle(Duration.ofMinutes(-1), 1);
    service.nudgeIdle(NUDGE_AFTER, 0);
    assertEquals(0, row(agentId).nudgeCount);
    assertNull(row(agentId).pendingText);
  }

  // --- the stale-idle repair (qits-1511) ---------------------------------------------------------

  private static final Duration STALE_AFTER = Duration.ofMinutes(65);

  /**
   * A quiet agent whose turn-ended report never came: {@code waitingSince} null, its last frame
   * {@code quiet} ago, its daemon reading it {@code state} (null: no reading, daemon not connected).
   * Its slot's liveness is dropped so a background pass does not drive it.
   */
  private String staleAgent(String workId, Duration quiet, AgentActivityState state) {
    String agentId = quietAgent(workId, quiet);
    liveness.markDead(row(agentId).workspaceId);
    Instant at = Instant.now().minus(quiet);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(UUID.fromString(agentId));
              row.waitingSince = null;
              row.lastActivityAt = at;
            });
    if (state != null) {
      activityView.report(agentId, state);
    }
    return agentId;
  }

  private List<FakeAgentWaitingReporter.Report> staleIdleRelays(String workId) {
    return reporter.reportsFor(workId).stream()
        .filter(r -> AgentService.CAUSE_STALE_IDLE.equals(r.cause()))
        .toList();
  }

  private void assertNotRepaired(String agentId, Duration after) {
    service.repairStaleIdle(after);
    AgentWorktree row = row(agentId);
    assertNull(row.waitingSince, "not treated as waiting");
    assertEquals(List.of(), staleIdleRelays(row.workId));
  }

  @Test
  void anIdleAgentWithNoTurnEndedReportIsTreatedAsWaitingAndThenNudged() {
    String agentId = staleAgent("w-stale-idle", Duration.ofMinutes(70), AgentActivityState.IDLE);
    try {
      Instant last = row(agentId).lastActivityAt;
      service.nudgeIdle(NUDGE_AFTER, 1);
      assertEquals(0, row(agentId).nudgeCount, "no waitingSince: the nudge cannot see it");

      service.repairStaleIdle(STALE_AFTER);

      AgentWorktree repaired = row(agentId);
      assertEquals(last, repaired.waitingSince, "waiting since its last frame");
      List<FakeAgentWaitingReporter.Report> relays = staleIdleRelays("w-stale-idle");
      assertEquals(1, relays.size(), reporter.reportsFor("w-stale-idle").toString());
      assertTrue(relays.get(0).waiting());
      assertEquals(last.toEpochMilli(), relays.get(0).at());

      service.repairStaleIdle(STALE_AFTER);
      assertEquals(1, staleIdleRelays("w-stale-idle").size(), "a second pass repairs nothing");

      service.nudgeIdle(NUDGE_AFTER, 1);
      assertEquals(1, row(agentId).nudgeCount, "nudgeable at once: 70 min of quiet");
      assertEquals(AgentService.nudgeText("w-stale-idle"), row(agentId).pendingText);
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void aWaitingAgentWithNoTurnEndedReportIsRepaired() {
    String agentId = staleAgent("w-stale-waiting", Duration.ofMinutes(70), AgentActivityState.WAITING);
    try {
      service.repairStaleIdle(STALE_AFTER);
      assertEquals(row(agentId).lastActivityAt, row(agentId).waitingSince);
      assertEquals(1, staleIdleRelays("w-stale-waiting").size());
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void aBusyAgentIsNotRepairedHoweverLongItIsQuiet() {
    String agentId = staleAgent("w-stale-busy", Duration.ofHours(3), AgentActivityState.BUSY);
    try {
      assertNotRepaired(agentId, STALE_AFTER);
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void anAgentWithNoReadingIsNotRepaired() {
    // No activity known: its daemon is not connected, so nothing says it is idle.
    String agentId = staleAgent("w-stale-unknown", Duration.ofHours(3), null);
    assertNotRepaired(agentId, STALE_AFTER);

    activityView.report(agentId, AgentActivityState.ENDED);
    try {
      assertNotRepaired(agentId, STALE_AFTER);
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void anAgentQuietForLessThanTheGraceIsNotRepaired() {
    String agentId = staleAgent("w-stale-recent", Duration.ofMinutes(30), AgentActivityState.IDLE);
    try {
      assertNotRepaired(agentId, STALE_AFTER);
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void anAgentWithSomethingPendingIsNotRepaired() {
    String agentId = staleAgent("w-stale-pending", Duration.ofMinutes(70), AgentActivityState.IDLE);
    try {
      QuarkusTransaction.requiringNew()
          .run(() -> agents.findById(UUID.fromString(agentId)).pendingText = "a turn to say");
      assertNotRepaired(agentId, STALE_AFTER);
    } finally {
      activityView.forget(agentId);
    }
  }

  @Test
  void aQueuedOrObsoleteAgentIsNotRepaired() {
    AgentService.Dispatch queued = dispatch("w-stale-queued", false, null);
    String queuedId = queued.agent().agentId();
    assertEquals(AgentRunState.QUEUED, row(queuedId).runState);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                agents.findById(UUID.fromString(queuedId)).lastActivityAt =
                    Instant.now().minus(Duration.ofHours(2)));
    activityView.report(queuedId, AgentActivityState.IDLE);

    String obsoleteId =
        staleAgent("w-stale-obsolete", Duration.ofMinutes(70), AgentActivityState.IDLE);
    releaseWrapperOf(obsoleteId);
    assertEquals(AgentState.OBSOLETE, row(obsoleteId).state);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agents.findById(UUID.fromString(obsoleteId));
              row.waitingSince = null;
              row.pendingText = null;
              row.lastActivityAt = Instant.now().minus(Duration.ofMinutes(70));
            });
    try {
      assertNotRepaired(queuedId, STALE_AFTER);
      assertNotRepaired(obsoleteId, STALE_AFTER);
    } finally {
      activityView.forget(queuedId);
      activityView.forget(obsoleteId);
    }
  }

  @Test
  void aZeroStaleTimeSwitchesTheRepairOff() {
    String agentId = staleAgent("w-stale-off", Duration.ofHours(3), AgentActivityState.IDLE);
    try {
      assertNotRepaired(agentId, Duration.ZERO);
      assertNotRepaired(agentId, Duration.ofMinutes(-1));
    } finally {
      activityView.forget(agentId);
    }
  }
}
