package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.workspaces.control.TargetPlacement.Lease;
import eu.wohlben.qits.workspaces.control.TargetPlacement.LeaseState;
import eu.wohlben.qits.workspaces.dto.WorkspaceDto;
import eu.wohlben.qits.workspaces.entity.AgentRunState;
import eu.wohlben.qits.workspaces.entity.AgentState;
import eu.wohlben.qits.workspaces.entity.AgentWorktree;
import eu.wohlben.qits.workspaces.entity.LegacyPlacement;
import eu.wohlben.qits.workspaces.entity.Workspace;
import eu.wohlben.qits.workspaces.entity.WorkspacePlacement;
import eu.wohlben.qits.workspaces.entity.WorkspaceRuntimeStatus;
import eu.wohlben.qits.workspaces.entity.WorkspaceStatus;
import eu.wohlben.qits.workspaces.error.BadRequestException;
import eu.wohlben.qits.workspaces.error.ConflictException;
import eu.wohlben.qits.workspaces.error.DomainException;
import eu.wohlben.qits.workspaces.error.TargetRefusals;
import eu.wohlben.qits.workspaces.events.AgentCleanupDeferred;
import eu.wohlben.qits.workspaces.events.AgentRemoved;
import eu.wohlben.qits.workspaces.events.AgentYielded;
import eu.wohlben.qits.workspaces.events.WorkspaceStopped;
import eu.wohlben.qits.workspaces.persistence.AgentWorktreeRepository;
import eu.wohlben.qits.workspaces.persistence.LegacyPlacementRepository;
import eu.wohlben.qits.workspaces.persistence.WorkspaceRepository;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * TARGET placement in {@link WorkspaceService} and {@link TargetLeaseStates} (epic qits-1481,
 * qits-1532), against {@link FakeTargetPlacement}: the create rule and its refusals, a start that
 * mints the lease's token and asks for a WORKSPACE lease, the lease states mapped onto the row, stop,
 * delete-container, recreate and resolution, the legacy adoption, the reconcile — and that a DIRECT
 * row never reaches the port.
 */
@QuarkusTest
public class WorkspaceTargetPlacementTest {

  private static final long AWAIT_MILLIS = 15_000;

  @Inject WorkspaceService workspaceService;
  @Inject TargetLeaseStates states;
  @Inject WorkspaceRepository workspaceRepository;
  @Inject LegacyPlacementRepository legacy;
  @Inject FakeRepositoryLookup repositories;
  @Inject FakeTargetPlacement placement;
  @Inject FakeContainerRuntime containers;
  @Inject FakeCredentialCommissioner commissioner;
  @Inject FakeWorkspaceDaemonProvisioner provisioner;
  @Inject FakeAgentDaemon agentDaemon;
  @Inject TestAgents agents;
  @Inject FakeWorkspaceDaemonLiveness liveness;
  @Inject AgentService agentService;
  @Inject AgentWorktreeRepository agentRows;
  @Inject RecordingLifecycleAnnouncer announced;

  @ConfigProperty(name = "qits.test.origins-dir")
  String dataDir;

  private final List<Long> rows = new ArrayList<>();

  @BeforeEach
  void aPublicDomain() {
    QuarkusMock.installMockForType(planesAt("wohlben.eu"), WorkspaceAddressPlanes.class);
  }

  private static WorkspaceAddressPlanes planesAt(String publicDomain) {
    return new WorkspaceAddressPlanes() {
      @Override
      public WorkspaceAddressPlane plane() {
        return WorkspaceAddressPlane.of(publicDomain, List.of("registry.dev.localhost:8080"));
      }
    };
  }

  @AfterEach
  void cleanUp() {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                rows.forEach(
                    id -> {
                      workspaceRepository
                          .findByIdOptional(id)
                          .filter(w -> w.status == WorkspaceStatus.ACTIVE)
                          .ifPresent(w -> w.status = WorkspaceStatus.ABANDONED);
                      legacy.deleteById(id);
                    }));
    rows.forEach(liveness::markDead);
    agents.retireAll();
    agentDaemon.reset();
    rows.clear();
    placement.reset();
    commissioner.reset();
    provisioner.reset();
  }

  // --- create ---------------------------------------------------------------------------------------

  @Test
  public void anAdminWorkspaceStatedOntoATargetIsRefusedBeforeAnyBranchIsPushed() throws Exception {
    String repoId = repo();

    BadRequestException refused =
        assertThrows(BadRequestException.class, () -> createTargetRow(repoId, "adm", true));
    assertEquals(400, refused.statusCode());
    assertFalse(workspaceService.branchExists(repoId, "adm"), "nothing was pushed");
  }

  @Test
  public void aRegularWorkspaceStatedOntoTheDirectPathIsRefused() throws Exception {
    String repoId = repo();

    DomainException refused =
        assertThrows(
            DomainException.class,
            () ->
                workspaceService.createWorkspace(
                    repoId, "plain", "master", "plain", null, false, false, false,
                    WorkspaceSubject.none(), WorkspacePlacement.DIRECT));
    assertEquals(TargetRefusals.DIRECT_PLACEMENT_REFUSED, refused.code());
    assertFalse(workspaceService.branchExists(repoId, "plain"), "nothing was pushed");
  }

  /**
   * A regular create is TARGET and asks for its lease at once: the token minted for it first (the
   * row's own context, no Git refs), then {@code createLease} with the row's id, the lease's
   * {@code detail} shown as the row's runtime error while it waits.
   */
  @Test
  public void aRegularCreateMintsTheLeasesTokenAndAsksForAWorkspaceLease() throws Exception {
    String repoId = repo();

    Workspace created = createTargetRow(repoId, "lease", false);

    Workspace row = read(created.id);
    assertEquals(WorkspacePlacement.TARGET, row.placement);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, row.runtimeStatus);
    assertNotNull(row.queuedAt);
    assertNotNull(row.leaseId);
    assertNull(row.targetId, "a QUEUED lease has no target");
    assertEquals(FakeTargetPlacement.WAITING, row.runtimeError);
    assertEquals(1, commissioner.tokensMintedFor(created.id).size());
    FakeCredentialCommissioner.MintedToken minted = commissioner.tokensMintedFor(created.id).get(0);
    assertEquals(List.of(), minted.gitRefs());
    assertEquals(minted.token().tokenId(), row.commissionedTokenId);

    TargetPlacement.LeaseRequest asked = placement.request(row.leaseId);
    assertEquals(created.id.longValue(), asked.rowId());
    assertNull(asked.adopt(), "no retired runner held it");
    assertNull(asked.pinTargetId());
    assertEquals("1000", asked.spec().user());
    assertTrue(asked.spec().image().contains("/qits/workspace:"), asked.spec().image());
    assertEquals(minted.token().token(), asked.spec().env().get("QITS_TOKEN"));
    assertFalse(asked.spec().env().containsKey("CLAUDE_CONFIG_DIR"));
    assertFalse(asked.spec().env().containsKey("HOME"));
    assertFalse(
        containers.exists(containers.containerName("lease", repoId)),
        "nothing ran on the platform host");
  }

  @Test
  public void startOnALiveRowIsANoOpAndASecondPressJoinsTheFirst() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "press");

    String processId = workspaceService.beginEnsureContainer(created.id);

    assertNotNull(processId);
    assertEquals(processId, workspaceService.beginEnsureContainer(created.id));
    assertEquals(1, creates(created.id), "one lease, however often it is pressed");
    for (WorkspaceRuntimeStatus live :
        List.of(WorkspaceRuntimeStatus.RUNNING, WorkspaceRuntimeStatus.PROVISIONING)) {
      update(created.id, w -> w.runtimeStatus = live);
      workspaceService.beginEnsureContainer(created.id);
      assertEquals(1, creates(created.id), live + " asks for nothing");
    }
  }

  @Test
  public void startWithNoEdgePlaneFailsTheRowAndAsksForNothing() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "noplane");
    QuarkusMock.installMockForType(planesAt("dev.localhost"), WorkspaceAddressPlanes.class);

    workspaceService.beginEnsureContainer(created.id);

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.FAILED, row.runtimeStatus);
    assertEquals(
        "EDGE_PLANE_UNCONFIGURED: QITS_DOMAIN 'dev.localhost' is not a public domain",
        row.runtimeError);
    assertEquals(0, creates(created.id));
  }

  @Test
  public void aStartThatCannotMintFailsTheRowAndAsksForNothing() throws Exception {
    String repoId = repo();
    commissioner.failTokens("qits-idp is unreachable");

    Workspace created = createTargetRow(repoId, "notok", false);

    Workspace row = read(created.id);
    assertEquals(WorkspaceStatus.ACTIVE, row.status, "the create stands");
    assertEquals(WorkspaceRuntimeStatus.FAILED, row.runtimeStatus);
    assertEquals("WORKSPACE_TOKEN_UNAVAILABLE: qits-idp is unreachable", row.runtimeError);
    assertNull(row.leaseId);
    assertEquals(0, creates(created.id));

    commissioner.reset();
    workspaceService.beginEnsureContainer(created.id);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, read(created.id).runtimeStatus, "minted now");
  }

  /** A refusal about the request is permanent: FAILED, saying what qits-system said. */
  @Test
  public void aLeaseQitsSystemRefusesFailsTheRowAndGivesTheTokenBack() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "refused");
    placement.refuse(
        new TargetPlacement.LeaseRefused(
            400, "IMAGE_NOT_ALLOWED", "a WORKSPACE slot runs only workspace images", null));

    workspaceService.beginEnsureContainer(created.id);

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.FAILED, row.runtimeStatus);
    assertTrue(row.runtimeError.startsWith("TARGET_REFUSED: "), row.runtimeError);
    assertNull(row.leaseId);
    assertNull(row.commissionedTokenId, "the token minted for it is given back");
    List<FakeCredentialCommissioner.MintedToken> minted = commissioner.tokensMintedFor(created.id);
    assertTrue(
        commissioner.tokensDeleted().contains(minted.get(minted.size() - 1).token().tokenId()),
        commissioner.tokensDeleted().toString());
  }

  /** qits-system not answering is a moment: 409, and the row is as it was. */
  @Test
  public void aStartQitsSystemDoesNotAnswerIs409AndLeavesTheRowStopped() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "down");
    placement.refuse(new TargetPlacement.LeaseRefused(-1, null, "connection refused", null));

    ConflictException refused =
        assertThrows(
            ConflictException.class, () -> workspaceService.beginEnsureContainer(created.id));

    assertEquals(TargetRefusals.TARGET_UNAVAILABLE, refused.code());
    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, row.runtimeStatus);
    assertNull(row.leaseId);
    assertNull(row.commissionedTokenId);
  }

  // --- the lease's states, mapped -------------------------------------------------------------------

  @Test
  public void grantedThenRunningWaitsForTheDaemonThenReadsRunning() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "up", false);
    UUID leaseId = read(created.id).leaseId;
    UUID target = UUID.randomUUID();

    states.observe(placement.move(leaseId, LeaseState.GRANTED, target, null, null));

    Workspace granted = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, granted.runtimeStatus);
    assertEquals(target, granted.targetId);
    assertNull(granted.runtimeError);
    assertNull(granted.queuedAt);

    states.observe(placement.move(leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    WorkspaceDto listed = listed(repoId, created.id);
    assertEquals(leaseId, listed.leaseId());
    assertEquals(target, listed.targetId());
    assertEquals(WorkspacePlacement.TARGET, listed.placement());
  }

  /** GRANTED on a QUEUED row shows the lease's detail (e.g. an image pull) as the runtime error. */
  @Test
  public void grantedWithADetailOnAQueuedRowShowsItWhileProvisioning() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "pulling", false);
    UUID leaseId = read(created.id).leaseId;
    String detail = "pulling registry.x/qits/workspace:2026.1027.144757 since 2026-10-27T19:55:49Z";

    states.observe(placement.move(leaseId, LeaseState.GRANTED, UUID.randomUUID(), null, detail));

    Workspace granted = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, granted.runtimeStatus);
    assertEquals(detail, granted.runtimeError);
  }

  /** A fresh GRANTED detail on a row already PROVISIONING replaces the old one, and it is written. */
  @Test
  public void grantedWithANewDetailOnAProvisioningRowUpdatesAndPersistsIt() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "stillpulling", false);
    UUID leaseId = read(created.id).leaseId;
    UUID target = UUID.randomUUID();
    states.observe(placement.move(leaseId, LeaseState.GRANTED, target, null, "pulling the image"));

    states.observe(
        placement.move(leaseId, LeaseState.GRANTED, target, null, "still pulling the image"));

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, row.runtimeStatus);
    assertEquals("still pulling the image", row.runtimeError);
  }

  /** RUNNING clears whatever pull detail GRANTED left on the row. */
  @Test
  public void runningClearsThePullDetailLeftByGranted() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "pulled", false);
    UUID leaseId = read(created.id).leaseId;
    UUID target = UUID.randomUUID();
    states.observe(placement.move(leaseId, LeaseState.GRANTED, target, null, "pulling the image"));
    assertEquals("pulling the image", read(created.id).runtimeError);

    states.observe(placement.move(leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    assertNull(read(created.id).runtimeError);
  }

  /** A GRANTED detail never overwrites an agent-kill error standing on the row. */
  @Test
  public void grantedWithADetailDoesNotOverwriteAnAgentKillError() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "killed", false);
    UUID leaseId = read(created.id).leaseId;
    UUID target = UUID.randomUUID();
    states.observe(placement.move(leaseId, LeaseState.GRANTED, target, null, "pulling the image"));
    String killError = AgentKills.describe(false, "cmd-1", null);
    update(created.id, w -> w.runtimeError = killError);

    states.observe(placement.move(leaseId, LeaseState.GRANTED, target, null, "pulling again"));

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, row.runtimeStatus);
    assertEquals(killError, row.runtimeError);
  }

  @Test
  public void aDaemonThatNeverDialsHomeFailsTheRow() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "nodaemon", false);
    UUID leaseId = read(created.id).leaseId;
    provisioner.answerTargetRows(id -> Optional.empty());

    states.observe(placement.move(leaseId, LeaseState.RUNNING, UUID.randomUUID(), null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.FAILED);

    assertTrue(read(created.id).runtimeError.startsWith("no workspace-daemon dialed home"));
  }

  /**
   * qits-1600: a container restarted over an existing {@code /workspace} reports {@code Provisioned}
   * before this service has observed its lease RUNNING. The start registered the slot when it asked
   * for the lease, so the report is kept, and the wait RUNNING starts takes it at once — the fake
   * drops a report that finds no slot and fails an await after two seconds, so RUNNING here is the
   * early report kept, not a timeout waited out.
   */
  @Test
  public void aProvisionedThatBeatsTheObservedRunningIsKeptAndTheRowReadsRunning()
      throws Exception {
    provisioner.reportTargetRowsThroughSlots();
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "early", false);
    UUID leaseId = read(created.id).leaseId;
    UUID target = UUID.randomUUID();
    states.observe(placement.move(leaseId, LeaseState.GRANTED, target, null, null));
    assertTrue(provisioner.hasSlot(created.id), "the start registered the slot at its lease");

    assertTrue(
        provisioner.reportTarget(created.id, ProvisionResult.ok("cafebabe")),
        "the early report is kept on the slot");
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, read(created.id).runtimeStatus);

    states.observe(placement.move(leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    assertNull(read(created.id).runtimeError);
    awaitNoSlot(created.id);
  }

  /** The ordinary order still holds: RUNNING observed first, the report after it. */
  @Test
  public void aProvisionedAfterTheObservedRunningReadsRunning() throws Exception {
    provisioner.reportTargetRowsThroughSlots();
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "late", false);
    UUID leaseId = read(created.id).leaseId;

    states.observe(placement.move(leaseId, LeaseState.RUNNING, UUID.randomUUID(), null, null));
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, read(created.id).runtimeStatus);
    assertTrue(provisioner.reportTarget(created.id, ProvisionResult.ok("cafebabe")));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    awaitNoSlot(created.id);
  }

  /**
   * A start that ends before its lease runs leaves no slot behind (qits-1600): not after an ENDED
   * lease, not after a stop, not after a refused lease — and the next start of the row never reads
   * an outcome a previous start's daemon left on its slot.
   */
  @Test
  public void anAbandonedStartLeavesNoSlotAndTheNextStartInheritsNoOutcome() throws Exception {
    provisioner.reportTargetRowsThroughSlots();
    String repoId = repo();

    Workspace ended = createTargetRow(repoId, "ended", false);
    states.observe(placement.move(read(ended.id).leaseId, LeaseState.ENDED, null, null, null));
    assertFalse(provisioner.hasSlot(ended.id), "an ENDED lease forgets the slot");

    Workspace exited = createTargetRow(repoId, "exited", false);
    states.observe(
        placement.move(read(exited.id).leaseId, LeaseState.EXITED, UUID.randomUUID(), 1, null));
    assertFalse(provisioner.hasSlot(exited.id), "an EXITED lease forgets the slot");

    Workspace stopped = createTargetRow(repoId, "stopped", false);
    assertTrue(
        provisioner.reportTarget(stopped.id, ProvisionResult.failed("a stale outcome")),
        "the first start's daemon reported");
    workspaceService.stopContainer(stopped.id);
    assertFalse(provisioner.hasSlot(stopped.id), "a stop forgets the slot");

    workspaceService.beginEnsureContainer(stopped.id);
    UUID second = read(stopped.id).leaseId;
    assertNotNull(second);
    states.observe(placement.move(second, LeaseState.RUNNING, UUID.randomUUID(), null, null));
    assertTrue(provisioner.reportTarget(stopped.id, ProvisionResult.ok("cafebabe")));
    awaitStatus(stopped.id, WorkspaceRuntimeStatus.RUNNING);

    // Last: the fake refuses every create from here on.
    Workspace refused = stoppedTargetRow(repoId, "refusedslot");
    placement.refuse(new TargetPlacement.LeaseRefused(-1, null, "connection refused", null));
    assertThrows(ConflictException.class, () -> workspaceService.beginEnsureContainer(refused.id));
    assertFalse(provisioner.hasSlot(refused.id), "a lease never had forgets the slot");
  }

  /** A RUNNING lease this process never asked for, on a PROVISIONING row, is a restart: RUNNING. */
  @Test
  public void aRunningLeaseAfterARestartReadsRunningWithoutAWait() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "restart");
    UUID leaseId = UUID.randomUUID();
    update(
        created.id,
        w -> {
          w.leaseId = leaseId;
          w.runtimeStatus = WorkspaceRuntimeStatus.PROVISIONING;
        });

    states.observe(
        new Lease(
            leaseId, created.id.toString(), LeaseState.RUNNING, UUID.randomUUID(), null, null,
            null, null, Instant.now()));

    assertEquals(WorkspaceRuntimeStatus.RUNNING, read(created.id).runtimeStatus);
  }

  @Test
  public void aFailedLeaseFailsTheRowDeletesItsTokenAndEndsTheLease() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "fails", false);
    Workspace queued = read(created.id);

    states.observe(
        placement.move(queued.leaseId, LeaseState.FAILED, UUID.randomUUID(), null, "pull failed"));

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.FAILED, row.runtimeStatus);
    assertEquals("pull failed", row.runtimeError);
    assertNull(row.commissionedTokenId);
    assertTrue(commissioner.tokensDeleted().contains(queued.commissionedTokenId));
    assertTrue(placement.calls().contains("end:" + queued.leaseId), placement.calls().toString());
    assertEquals(queued.leaseId, row.leaseId, "named until the lease is ENDED");

    states.observe(placement.move(queued.leaseId, LeaseState.ENDED, null, null, null));
    assertNull(read(created.id).leaseId);
    assertEquals(WorkspaceRuntimeStatus.FAILED, read(created.id).runtimeStatus);
  }

  @Test
  public void anExitedLeaseStopsTheRowAndTheNextStartAsksForAFreshLease() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "exits", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    states.observe(placement.move(queued.leaseId, LeaseState.EXITED, target, 137, null));

    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(created.id).runtimeStatus);
    assertEquals(
        List.of("the container exited, so its lease ends"), placement.endReasons(queued.leaseId));
    assertTrue(commissioner.tokensDeleted().contains(queued.commissionedTokenId));
    // The end the exit asked for left it ENDING; qits-system reports it ENDED later.
    placement.move(queued.leaseId, LeaseState.ENDED, target, 137, null);

    workspaceService.beginEnsureContainer(created.id);

    Workspace restarted = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, restarted.runtimeStatus);
    assertNotNull(restarted.leaseId);
    assertFalse(queued.leaseId.equals(restarted.leaseId), "a new lease");
    assertEquals(2, commissioner.tokensMintedFor(created.id).size(), "one token per lease");
    assertEquals(
        List.of("the container exited, so its lease ends", "retired by a new start"),
        placement.endReasons(queued.leaseId),
        "the start retired the lease the row still named");
  }

  // --- OOM kills (qits-1818) -------------------------------------------------------------------------

  @Test
  public void aRunningLeaseReadingOomKillsSetsTheFields() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "oom-set", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 1L, "LEASE"));

    Workspace row = read(created.id);
    assertEquals(1L, row.oomKills);
    assertEquals("LEASE", row.oomScope);
  }

  @Test
  public void aLowerOomKillsReadingDoesNotLowerIt() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "oom-lower", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 5L, "NODE"));

    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 2L, "LEASE"));

    Workspace row = read(created.id);
    assertEquals(5L, row.oomKills, "never lowered");
    assertEquals("NODE", row.oomScope, "the scope of the higher reading stands with it");
  }

  @Test
  public void aNullOomKillsReadingChangesNothing() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "oom-null", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 1L, "LEASE"));

    // A detail-only refresh of the same RUNNING lease, naming no OOM reading.
    states.observe(
        new Lease(
            queued.leaseId, queued.id.toString(), LeaseState.RUNNING, target, null, null, null,
            null, Instant.now()));

    Workspace row = read(created.id);
    assertEquals(1L, row.oomKills, "a null reading is no information, not a reset");
    assertEquals("LEASE", row.oomScope);
  }

  @Test
  public void aNewLeaseResetsOomKillsAndScope() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "oom-reset", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 4L, "LEASE"));
    assertEquals(4L, read(created.id).oomKills);

    states.observe(placement.move(queued.leaseId, LeaseState.EXITED, target, 137, null));
    placement.move(queued.leaseId, LeaseState.ENDED, target, 137, null);

    workspaceService.beginEnsureContainer(created.id);

    Workspace restarted = read(created.id);
    assertFalse(queued.leaseId.equals(restarted.leaseId), "a new lease");
    assertNull(restarted.oomKills);
    assertNull(restarted.oomScope);
  }

  /**
   * A rise is said to the slot's agent once (qits-2362): the delta from null, then from the last
   * reading; the same count again, or a lower one, says nothing more.
   */
  @Test
  public void anOomKillsRiseIsToldToTheSlotsAgentOncePerRise() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "oom-tell", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    UUID agent = agents.placeOn(repoId, created.id, "qits-2362");

    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 2L, "LEASE"));
    agentService.awaitSchedulerIdle();

    String first =
        "fyi: the OOM killer took 2 process(es) in your workspace on "
            + target
            + " (LEASE); a command that exited 137 was killed, not failed";
    assertEquals(first, agentRow(agent).pendingText, "null counts as 0: a rise of 2");

    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 2L, "LEASE"));
    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 1L, "NODE"));
    agentService.awaitSchedulerIdle();
    assertEquals(first, agentRow(agent).pendingText, "the same count, then a lower one: nothing");

    states.observe(
        placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 5L, "NODE"));
    agentService.awaitSchedulerIdle();
    assertEquals(
        first
            + "\n\nfyi: the OOM killer took 3 process(es) in your workspace on "
            + target
            + " (NODE); a command that exited 137 was killed, not failed",
        agentRow(agent).pendingText,
        "the next rise is its own turn, by its delta");
  }

  /** A rise on a row with no agent in it tells nobody, and the lease is handled as ever. */
  @Test
  public void anOomKillsRiseWithNoAgentStillRecordsTheReading() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "oom-alone", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    assertEquals(
        TargetLeaseStates.Outcome.CHANGED,
        states.observe(
            placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null, 1L, "LEASE")));
    assertEquals(1L, read(created.id).oomKills);
  }

  // --- stop, delete, recreate, resolution ----------------------------------------------------------

  @Test
  public void stoppingAQueuedLeaseEndsItAtOnceAndGivesTheTokenBack() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "stopq", false);
    Workspace queued = read(created.id);

    workspaceService.stopContainer(created.id);

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, row.runtimeStatus);
    assertNull(row.leaseId);
    assertNull(row.commissionedTokenId);
    assertEquals(LeaseState.ENDED, placement.lease(queued.leaseId).state());
    // The commissioner is the suite's: the scheduler may hand back other tests' tokens meanwhile.
    assertTrue(commissioner.tokensDeleted().contains(queued.commissionedTokenId));
  }

  @Test
  public void stoppingARunningLeaseLeavesItEndingUntilTheTargetReportsItGone() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "stopr", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);

    workspaceService.stopContainer(created.id);

    Workspace stopped = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, stopped.runtimeStatus);
    assertEquals(queued.leaseId, stopped.leaseId);
    assertEquals(LeaseState.ENDING, placement.lease(queued.leaseId).state());
    assertFalse(
        commissioner.tokensDeleted().contains(queued.commissionedTokenId),
        "the container still runs");

    states.observe(placement.move(queued.leaseId, LeaseState.ENDED, target, null, null));

    Workspace ended = read(created.id);
    assertNull(ended.leaseId);
    assertNull(ended.targetId);
    assertNull(ended.commissionedTokenId);
    // The commissioner is the suite's: the scheduler may hand back other tests' tokens meanwhile.
    assertTrue(commissioner.tokensDeleted().contains(queued.commissionedTokenId));
  }

  // --- a stopped slot's agents (qits-2265) ---------------------------------------------------------

  /**
   * The bug: a person's stop-container ended the slot's lease and left its agent RUNNING, so the
   * turn a timed-out wait wrote was never said — every pass found the daemon gone and returned.
   * Stopped, the agent is YIELDED and forgotten as started; its wake brings the slot up again.
   */
  @Test
  public void aWakeIntoAStoppedSlotAsksForANewLease() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "wake", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    UUID agent = agents.placeOn(repoId, created.id, "qits-2265");
    liveness.markLive(created.id);
    pass();
    assertTrue(agentService.isStarted(agent), "started in its slot");

    workspaceService.stopContainer(created.id, "alice");
    // The container goes: its daemon's socket drops, then the target reports the lease ENDED.
    liveness.markDead(created.id);
    agentService.onDaemonConnection(created.id);
    states.observe(
        placement.move(queued.leaseId, LeaseState.ENDED, target, null, "stop-container by alice"));
    agentService.awaitSchedulerIdle();

    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(created.id).runtimeStatus);
    assertNull(read(created.id).leaseId);
    assertEquals(List.of("stop-container by alice"), placement.endReasons(queued.leaseId));
    assertEquals(AgentRunState.YIELDED, agentRow(agent).runState, "its slot was stopped");
    assertFalse(agentService.isStarted(agent));
    assertEquals(
        1, announced.of(AgentYielded.class, e -> e.agentId().equals(agent.toString())).size());
    List<WorkspaceStopped> stopped =
        announced.of(WorkspaceStopped.class, e -> e.workspaceId().equals(created.id.toString()));
    assertEquals(1, stopped.size(), "announced by the door, not again by the ENDED");
    assertEquals("alice", stopped.get(0).stoppedBy());
    assertEquals("stop-container by alice", stopped.get(0).reason());
    assertEquals(List.of(agent.toString()), stopped.get(0).affectedAgentIds());
    assertEquals(repoId, stopped.get(0).repositoryId());
    assertEquals(1, creates(created.id), "the create's lease only: no turn, nothing brought it up");

    // A wait of the agent's timed out: its wake is a pending turn, as AgentWaits writes it.
    placement.clearCalls();
    pending(agent, "Your wait \"ci\" timed out.");
    pass();

    assertEquals(AgentRunState.RUNNING, agentRow(agent).runState, "resumed for its turn");
    assertEquals(1, creates(created.id), "the stopped slot asked for a new lease");
    assertEquals(WorkspaceRuntimeStatus.QUEUED, read(created.id).runtimeStatus);
    assertEquals("Your wait \"ci\" timed out.", agentRow(agent).pendingText, "said once it runs");
  }

  /** An agent a person stopped stays STOPPED when its wait wakes it, and so does its slot. */
  @Test
  public void aStoppedAgentsWakeAsksForNoLease() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "wake-stopped");
    UUID agent =
        agents.placeOn(repoId, created.id, "qits-2265-stopped", AgentRunState.STOPPED);
    pending(agent, "Your wait \"ci\" timed out.");

    pass();
    pass();

    assertEquals(0, creates(created.id), "nothing brings a stopped agent's slot up");
    assertEquals(AgentRunState.STOPPED, agentRow(agent).runState);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(created.id).runtimeStatus);
  }

  /** A start of a stopped slot that came to nothing is not asked again on the next pass. */
  @Test
  public void aRefusedSlotStartIsNotAskedAgainOnTheNextPass() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "wake-refused");
    placement.refuse(new TargetPlacement.LeaseRefused(409, null, "qits-system is busy", null));
    UUID agent = agents.placeOn(repoId, created.id, "qits-2265-refused");
    pending(agent, "Your wait \"ci\" timed out.");

    pass();
    assertEquals(1, creates(created.id), "the turn asked for a lease");
    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(created.id).runtimeStatus, "refused");

    pass();
    pass();
    assertEquals(1, creates(created.id), "the backoff holds the next asks");
    assertEquals("Your wait \"ci\" timed out.", agentRow(agent).pendingText, "still to be said");
  }

  /**
   * The gap live verification found: the wake's restart failed — no daemon dialed home, the row
   * FAILED and still naming its lease — and the agent's worktree is in that volume, so it waited
   * for the slot and nothing ever started it again. A turn to hear asks for a new lease, under the
   * same per-slot backoff, and the start retires the lease the row still named.
   */
  @Test
  public void aTurnIntoASlotWhoseRestartFailedAsksForANewLeaseUnderTheBackoff() throws Exception {
    String repoId = repo();
    Workspace created = failedTargetRow(repoId, "wake-failed");
    UUID failedLease = created.leaseId;
    UUID agent = agents.placeOn(repoId, created.id, "qits-2265-failed");
    pending(agent, "Your wait \"ci\" timed out.");

    long began = System.nanoTime();
    agentService.reconcile();
    long passMillis = (System.nanoTime() - began) / 1_000_000;
    assertTrue(passMillis < 5_000, "the pass does not wait out the lease's end: " + passMillis);

    // The start runs off the pass, waiting for the lease it retired; the target then reports it.
    awaitCall("end:" + failedLease);
    assertEquals(0, creates(created.id), "no new lease while the old one is ending");
    placement.move(
        failedLease, LeaseState.ENDED, placement.lease(failedLease).targetId(), null, null);
    agentService.awaitSlotStartsIdle();

    assertEquals(1, creates(created.id), "the failed slot asked for a new lease");
    Workspace restarted = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, restarted.runtimeStatus);
    assertFalse(failedLease.equals(restarted.leaseId), "a new lease");
    assertEquals(
        List.of("retired by a new start"),
        placement.endReasons(failedLease),
        "the start retired the lease the failed row still named");
    AgentWorktree waiting = agentRow(agent);
    assertEquals(created.id, waiting.workspaceId, "it stays where its worktree is");
    assertEquals("Your wait \"ci\" timed out.", waiting.pendingText, "said once it runs");

    // The retry fails as well: the next passes wait out the backoff.
    failAgain(created.id);
    pass();
    pass();
    assertEquals(1, creates(created.id), "the backoff holds the next asks");
    assertNotNull(agentRow(agent).startRefusal, "its view says why it waits");
    assertTrue(
        agentRow(agent).startRefusal.contains("the agent's worktree is there"),
        agentRow(agent).startRefusal);

    agentService.pastSlotStartBackoff(created.id);
    pass();
    assertEquals(2, creates(created.id), "past the backoff it is asked again");
  }

  // --- a closed item's agent releases its slot whatever the slot's state (qits-2735) -------------

  /**
   * Slot 8504: an agent dispatched, dropped 26 s later and stopped, never started, its instruction
   * still pending, on a slot whose start FAILED. TURN_PENDING held it for 18 days, and with it the
   * slot. Nothing of it is on the slot, so it goes at once, and the empty slot after it.
   */
  @Test
  public void aNeverStartedStoppedAgentWithAPendingTurnLeavesItsFailedSlotAndTheSlotGoes()
      throws Exception {
    String repoId = repo();
    Workspace created = failedTargetRow(repoId, "never-started");
    asSlot(created.id);
    UUID agent = agents.placeUnstartedOn(repoId, created.id, "qits-9001");
    obsolete(agent, "DROPPED", AgentRunState.STOPPED, Instant.now());
    pending(agent, "go");

    agentService.cleanUp();

    AgentWorktree removed = agentRow(agent);
    assertEquals(AgentState.REMOVED, removed.state);
    assertNull(removed.pendingText, "the instruction for a closed item goes with it");
    AgentRemoved event = removedEvent(agent);
    assertEquals(AgentRemoved.OBSOLETE_NEVER_STARTED, event.reason());
    assertTrue(event.detail().contains("workspace " + created.id), event.detail());
    assertEquals(0, creates(created.id), "a slot that holds nothing of it is not brought up");

    agentService.removeEmptyWorkspaces();
    assertEquals(WorkspaceStatus.ABANDONED, read(created.id).status, "the slot is released");
  }

  /** Agent 2559805c after the desk's discard: its slot is gone, its pending turn holds nothing. */
  @Test
  public void anAgentWhoseSlotIsGoneIsRemovedDespiteAPendingTurnAndRecentActivity()
      throws Exception {
    String repoId = repo();
    Workspace created = failedTargetRow(repoId, "slot-gone");
    UUID agent = agents.placeOn(repoId, created.id, "qits-9002", AgentRunState.YIELDED);
    obsolete(agent, "DROPPED", AgentRunState.YIELDED, Instant.now());
    pending(agent, "go");
    QuarkusTransaction.requiringNew()
        .run(() -> agentRows.findById(agent).lastActivityAt = Instant.now());
    update(created.id, w -> w.status = WorkspaceStatus.ABANDONED);

    agentService.cleanUp();

    assertEquals(AgentState.REMOVED, agentRow(agent).state);
    assertEquals(AgentRemoved.OBSOLETE_WORKSPACE_GONE, removedEvent(agent).reason());
  }

  /**
   * An agent started on a slot that then FAILED may have its worktree in that volume: the slot is
   * started for the cleanup check under the per-slot backoff, and once the grace has passed with the
   * slot still FAILED the agent is removed unchecked, naming where its work was, and the slot goes.
   */
  @Test
  public void aStartedAgentsFailedSlotIsRetriedThenReleasedAfterTheGrace() throws Exception {
    String repoId = repo();
    Workspace created = failedTargetRow(repoId, "failed-grace");
    asSlot(created.id);
    UUID failedLease = created.leaseId;
    UUID agent = agents.placeOn(repoId, created.id, "qits-9003", AgentRunState.YIELDED);
    obsolete(agent, "DONE", AgentRunState.YIELDED, Instant.now());
    String branch = agentRow(agent).wrapperBranch;

    agentService.cleanUp();

    assertEquals(AgentState.OBSOLETE, agentRow(agent).state, "within the grace it waits");
    List<AgentCleanupDeferred> deferred =
        announced.of(AgentCleanupDeferred.class, e -> e.agentId().equals(agent.toString()));
    assertEquals(1, deferred.size(), deferred.toString());
    assertEquals(AgentCleanupDeferred.SLOT_FAILED, deferred.get(0).reason());
    assertNamesWhereItsWorkIs(deferred.get(0).detail(), created.id, agent, "qits-9003", branch);
    // The start runs off the pass and retires the lease the FAILED row still names.
    awaitCall("end:" + failedLease);
    placement.move(
        failedLease, LeaseState.ENDED, placement.lease(failedLease).targetId(), null, null);
    agentService.awaitSlotStartsIdle();
    assertEquals(1, creates(created.id), "the FAILED slot was started for the check");

    // It fails again: the backoff holds the next ask, and the agent still waits.
    failAgain(created.id);
    agentService.cleanUp();
    agentService.awaitSlotStartsIdle();
    assertEquals(1, creates(created.id), "the backoff holds the next ask");
    assertEquals(AgentState.OBSOLETE, agentRow(agent).state);

    // Past the grace, still FAILED: removed without its check, and the slot is released.
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                agentRows.findById(agent).obsoleteAt =
                    Instant.now().minus(Duration.ofHours(25)));
    agentService.cleanUp();

    assertEquals(AgentState.REMOVED, agentRow(agent).state);
    AgentRemoved event = removedEvent(agent);
    assertEquals(AgentRemoved.FAILED_SLOT_UNCHECKED, event.reason());
    assertFalse(event.harnessStopped());
    assertNamesWhereItsWorkIs(event.detail(), created.id, agent, "qits-9003", branch);
    assertTrue(event.detail().contains("no workspace-daemon dialed home"), event.detail());

    agentService.removeEmptyWorkspaces();
    assertEquals(WorkspaceStatus.ABANDONED, read(created.id).status, "the slot is released");
  }

  /** A stopped agent cannot hear the cleanup prompt: its leftover work is left for a person. */
  @Test
  public void aStoppedAgentWithLeftoverWorkIsNotPromptedButLeftVisibly() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "stopped-leftover", false);
    UUID agent = agents.placeOn(repoId, created.id, "qits-9004", AgentRunState.STOPPED);
    obsolete(agent, "DROPPED", AgentRunState.STOPPED, Instant.now());
    agentDaemon.leftover(
        agent.toString(), new AgentDaemon.CleanupCheck(false, List.of("wrapper"), List.of()));
    liveness.markLive(created.id);

    agentService.cleanUp();

    AgentWorktree left = agentRow(agent);
    assertEquals(AgentState.OBSOLETE, left.state, "leftover work is never deleted");
    assertNull(left.pendingText, "no prompt it would never hear");
    assertNull(left.cleanupPromptedAt);
    List<AgentCleanupDeferred> deferred =
        announced.of(AgentCleanupDeferred.class, e -> e.agentId().equals(agent.toString()));
    assertEquals(1, deferred.size(), deferred.toString());
    assertEquals(AgentCleanupDeferred.LEFTOVER_WORK_STOPPED, deferred.get(0).reason());
    String detail = deferred.get(0).detail();
    assertTrue(detail.contains("uncommitted changes in wrapper"), detail);
    assertTrue(detail.contains("item qits-9004"), detail);
    assertEquals(WorkspaceStatus.ACTIVE, read(created.id).status, "its slot stays for the person");
  }

  /** The row is a slot (qits-1152): it names no branch of its own, as the agents' slots do. */
  private void asSlot(Long rowId) {
    update(rowId, w -> w.branch = null);
  }

  /** The agent is OBSOLETE, its item at {@code status}, idle for an hour. */
  private void obsolete(UUID id, String status, AgentRunState runState, Instant obsoleteAt) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = agentRows.findById(id);
              row.state = AgentState.OBSOLETE;
              row.obsoleteAt = obsoleteAt;
              row.entityStatus = status;
              row.runState = runState;
              row.lastActivityAt = Instant.now().minus(Duration.ofHours(1));
            });
  }

  private AgentRemoved removedEvent(UUID agent) {
    List<AgentRemoved> removed =
        announced.of(AgentRemoved.class, e -> e.agentId().equals(agent.toString()));
    assertEquals(1, removed.size(), removed.toString());
    return removed.get(0);
  }

  private static void assertNamesWhereItsWorkIs(
      String detail, Long slot, UUID agent, String item, String branch) {
    for (String part :
        List.of("slot " + slot, "agent " + agent, "item " + item, "branch " + branch)) {
      assertTrue(detail.contains(part), part + " in: " + detail);
    }
  }

  /** A FAILED slot whose agent has nothing to hear is left as it is. */
  @Test
  public void aFailedSlotWithNoTurnAsksForNoLease() throws Exception {
    String repoId = repo();
    Workspace created = failedTargetRow(repoId, "failed-quiet");
    UUID agent =
        agents.placeOn(repoId, created.id, "qits-2265-failed-quiet", AgentRunState.YIELDED);

    pass();
    pass();

    assertEquals(0, creates(created.id), "nothing to hear, nothing brought up");
    assertEquals(WorkspaceRuntimeStatus.FAILED, read(created.id).runtimeStatus);
    assertEquals(AgentRunState.YIELDED, agentRow(agent).runState);
  }

  /** A stopped agent's wake does not bring its FAILED slot up either. */
  @Test
  public void aStoppedAgentInAFailedSlotAsksForNoLease() throws Exception {
    String repoId = repo();
    Workspace created = failedTargetRow(repoId, "failed-stopped");
    UUID agent =
        agents.placeOn(repoId, created.id, "qits-2265-failed-stopped", AgentRunState.STOPPED);
    pending(agent, "Your wait \"ci\" timed out.");

    pass();
    pass();

    assertEquals(0, creates(created.id), "nothing brings a stopped agent's slot up");
    assertEquals(AgentRunState.STOPPED, agentRow(agent).runState);
    assertEquals(WorkspaceRuntimeStatus.FAILED, read(created.id).runtimeStatus);
  }

  /** A slot with no turn for anyone stays stopped: a stop is not undone by the next pass. */
  @Test
  public void aStoppedSlotWithNoTurnStaysStopped() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "stop-quiet", false);
    UUID agent = agents.placeOn(repoId, created.id, "qits-2265-quiet");

    workspaceService.stopContainer(created.id, "alice");
    pass();
    pass();

    assertEquals(AgentRunState.YIELDED, agentRow(agent).runState);
    assertEquals(1, creates(created.id), "the create's lease only");
    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(created.id).runtimeStatus);
  }

  /**
   * A lease that ends under a live row — an operator ended it, or qits-system lost the target —
   * stops the slot the same way, with no principal and the lease's detail as the reason.
   */
  @Test
  public void aLeaseEndingUnderALiveRowYieldsItsAgentsAndSaysItsDetail() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "ended-live", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    UUID agent = agents.placeOn(repoId, created.id, "qits-2265-ended");
    UUID stopped =
        agents.placeOn(repoId, created.id, "qits-2265-ended-stopped", AgentRunState.STOPPED);

    states.observe(
        placement.move(queued.leaseId, LeaseState.ENDED, target, null, "ended by operator carol"));

    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(created.id).runtimeStatus);
    assertEquals(AgentRunState.YIELDED, agentRow(agent).runState);
    assertEquals(AgentRunState.STOPPED, agentRow(stopped).runState, "a stopped agent is left alone");
    List<WorkspaceStopped> said =
        announced.of(WorkspaceStopped.class, e -> e.workspaceId().equals(created.id.toString()));
    assertEquals(1, said.size());
    assertNull(said.get(0).stoppedBy());
    assertEquals("ended by operator carol", said.get(0).reason());
    assertEquals(List.of(agent.toString(), stopped.toString()), said.get(0).affectedAgentIds());
  }

  @Test
  public void deletingTheContainerEndsTheLeaseAndPurgesTheWorkVolume() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "del", false);
    Workspace queued = read(created.id);
    placement.endsAtOnce();

    workspaceService.deleteContainer(created.id, "bob");

    assertEquals(List.of("delete-container by bob"), placement.endReasons(queued.leaseId));
    assertEquals(List.of("ws-" + created.id), placement.purged());
    Workspace row = read(created.id);
    assertEquals(WorkspaceStatus.ACTIVE, row.status);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, row.runtimeStatus);
    assertNull(row.leaseId);
    assertNull(row.adoptedVolume);
    assertNull(row.commissionedTokenId);
    assertTrue(commissioner.tokensDeleted().contains(queued.commissionedTokenId));
  }

  @Test
  public void recreateRefusesAnAgentWithLeftoverWorkBeforeTheLeaseIsTouched() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "recr-held", false);
    Workspace queued = read(created.id);
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, UUID.randomUUID(), null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    UUID agent = agents.placeOn(repoId, created.id, "qits-77");
    agentDaemon.leftover(
        agent.toString(),
        new AgentDaemon.CleanupCheck(
            false,
            List.of(),
            List.of(new AgentDaemon.CleanupCheck.Unpushed("qits-ci", "ticket/qits-77", 1))));

    BadRequestException ex =
        assertThrows(
            BadRequestException.class, () -> workspaceService.beginRecreateContainer(created.id));

    assertEquals("AGENT_HAS_LEFTOVER_WORK", ex.code());
    assertFalse(placement.calls().contains("end:" + queued.leaseId));
    assertEquals(WorkspaceRuntimeStatus.RUNNING, read(created.id).runtimeStatus);
  }

  @Test
  public void recreateDeletesTheContainerThenAsksForAFreshLease() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "recr", false);
    Workspace queued = read(created.id);
    placement.endsAtOnce();

    String processId = workspaceService.beginRecreateContainer(created.id, "bob");

    assertNotNull(processId);
    assertEquals(List.of("recreate by bob"), placement.endReasons(queued.leaseId));
    assertEquals(List.of("ws-" + created.id), placement.purged());
    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, row.runtimeStatus);
    assertNotNull(row.leaseId);
    assertFalse(queued.leaseId.equals(row.leaseId));
    assertEquals(2, commissioner.tokensMintedFor(created.id).size());
  }

  /**
   * Two starts of one row at once (qits-2979): the second gives back the token the first stored
   * and stores its own, while the first's lease request, composed with the first token, is in
   * flight. The first must not record that lease: its container would hold a deleted token. It ends
   * it, and the second's lease, which carries the token the row holds, is the row's.
   */
  @Test
  public void aStartWhoseTokenASecondStartReplacedDoesNotRecordItsLease() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "two-starts");
    CountDownLatch secondAsking = new CountDownLatch(1);
    CountDownLatch firstDone = new CountDownLatch(1);
    ExecutorService second = Executors.newSingleThreadExecutor();
    AtomicReference<Future<?>> secondStart = new AtomicReference<>();
    try {
      placement.onCreate(
          () -> {
            placement.onCreate(
                () -> {
                  secondAsking.countDown();
                  awaitLatch(firstDone);
                });
            secondStart.set(
                second.submit(
                    () -> {
                      ManagedContext request = Arc.container().requestContext();
                      request.activate();
                      try {
                        workspaceService.beginEnsureContainer(created.id);
                      } finally {
                        request.terminate();
                      }
                    }));
            awaitLatch(secondAsking);
          });

      workspaceService.beginEnsureContainer(created.id);
      firstDone.countDown();
      secondStart.get().get(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
    } finally {
      firstDone.countDown();
      second.shutdownNow();
    }

    List<FakeCredentialCommissioner.MintedToken> minted = commissioner.tokensMintedFor(created.id);
    assertEquals(3, minted.size(), "the create's, then one per start");
    WorkspaceToken first = minted.get(1).token();
    WorkspaceToken secondToken = minted.get(2).token();
    assertTrue(commissioner.tokensDeleted().contains(first.tokenId()), "the second gave it back");
    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, row.runtimeStatus);
    assertEquals(secondToken.tokenId(), row.commissionedTokenId);
    assertEquals(
        secondToken.token(),
        placement.request(row.leaseId).spec().env().get("QITS_TOKEN"),
        "the recorded lease carries the token the row holds, not a deleted one");
    List<UUID> asked =
        placement.calls().stream()
            .filter(call -> call.startsWith("end:"))
            .map(call -> UUID.fromString(call.substring("end:".length())))
            .toList();
    assertEquals(1, asked.size(), "the lease nobody holds is ended: " + placement.calls());
    assertFalse(asked.get(0).equals(row.leaseId));
    assertEquals(
        first.token(), placement.request(asked.get(0)).spec().env().get("QITS_TOKEN"));
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      assertTrue(latch.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "the other start got there");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Test
  public void aResolutionEndsTheLeaseAndPurgesTheVolumeOnceItIsEnded() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "discard", false);
    Workspace queued = read(created.id);
    UUID target = UUID.randomUUID();
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, target, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    containers.clearTeardownCalls();

    workspaceService.discardWorkspace(created.id, null, true);

    Workspace resolved = read(created.id);
    assertEquals(WorkspaceStatus.ABANDONED, resolved.status);
    assertEquals(WorkspaceRuntimeStatus.STOPPED, resolved.runtimeStatus);
    assertTrue(placement.calls().contains("end:" + queued.leaseId), placement.calls().toString());
    assertEquals(List.of("released: workspace resolved"), placement.endReasons(queued.leaseId));
    assertEquals(queued.leaseId, resolved.leaseId, "named until it is ENDED");
    assertEquals(List.of(), placement.purged(), "not while the lease is ending");
    assertEquals(List.of(), containers.teardownCalls(), "qits-containers was not asked");

    states.observe(placement.move(queued.leaseId, LeaseState.ENDED, target, null, null));

    assertEquals(List.of("ws-" + created.id), placement.purged());
    assertNull(read(created.id).leaseId);
  }

  // --- legacy adoption ------------------------------------------------------------------------------

  /**
   * A row a retired runner held: its first lease adopts the old container and volume, pinned to the
   * target on the same node (matched here by the runner's name: the runner never reported an engine
   * id or a host name), and the entry goes once that lease is RUNNING. Every later lease of the row
   * still names the adopted volume.
   */
  @Test
  public void aLegacyRowsLeasesAdoptTheOldVolumePinnedToItsNode() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "legacy");
    UUID oldRunner = UUID.fromString("8d45fd1d-0000-4000-8000-000000000001");
    UUID node = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LegacyPlacement entry = new LegacyPlacement();
              entry.rowId = created.id;
              entry.oldRunnerId = oldRunner;
              entry.runnerName = "ws-proof";
              legacy.persist(entry);
            });
    placement.targets(
        List.of(
            new TargetPlacement.Target(UUID.randomUUID(), "localhost", null, null),
            new TargetPlacement.Target(node, "ws-proof", null, null)));
    String adopted = "qits-workspaces-runner-ws-" + created.id + "-8d45fd1d";

    workspaceService.beginEnsureContainer(created.id);

    Workspace row = read(created.id);
    TargetPlacement.LeaseRequest first = placement.request(row.leaseId);
    assertEquals(new TargetPlacement.Adopt(adopted, adopted), first.adopt());
    assertEquals(node, first.pinTargetId());
    assertEquals(adopted, row.adoptedVolume);

    states.observe(placement.move(row.leaseId, LeaseState.RUNNING, node, null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    assertTrue(
        QuarkusTransaction.requiringNew().call(() -> legacy.findByIdOptional(created.id)).isEmpty(),
        "the entry has done its work");

    workspaceService.stopContainer(created.id);
    states.observe(placement.move(row.leaseId, LeaseState.ENDED, node, null, null));
    workspaceService.beginEnsureContainer(created.id);

    TargetPlacement.LeaseRequest next = placement.request(read(created.id).leaseId);
    assertEquals(new TargetPlacement.Adopt(adopted, adopted), next.adopt(), "for its whole life");
    assertNull(next.pinTargetId(), "qits-system pins it to its work volume's target itself");
  }

  /**
   * No target on the old runner's node yet: the row waits QUEUED, saying for which target, and no
   * lease is asked for and no token minted — an unpinned lease would start it fresh elsewhere and
   * strand its volume. Once the target is installed, the next retry asks for the adopting, pinned
   * lease.
   */
  @Test
  public void aLegacyRowWaitsForItsTargetAndIsAdoptedOnceItIsInstalled() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "waits");
    UUID oldRunner = UUID.fromString("8d45fd1d-0000-4000-8000-000000000002");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LegacyPlacement entry = new LegacyPlacement();
              entry.rowId = created.id;
              entry.oldRunnerId = oldRunner;
              entry.runnerName = "ws-proof";
              legacy.persist(entry);
            });
    placement.targets(
        List.of(new TargetPlacement.Target(UUID.randomUUID(), "localhost", null, null)));
    int mintedBefore = commissioner.tokensMintedFor(created.id).size();

    workspaceService.beginEnsureContainer(created.id);

    Workspace waiting = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, waiting.runtimeStatus);
    assertEquals(
        "waiting for target ws-proof to be installed (it holds this workspace's volume)",
        waiting.runtimeError);
    assertNull(waiting.leaseId);
    assertNull(waiting.commissionedTokenId);
    assertEquals(0, creates(created.id), "no lease is asked for");
    assertEquals(
        mintedBefore, commissioner.tokensMintedFor(created.id).size(), "and no token minted");

    workspaceService.startWaitingLegacyRows();
    assertEquals(0, creates(created.id), "a retry with still no target waits on");

    UUID node = UUID.randomUUID();
    placement.targets(
        List.of(
            new TargetPlacement.Target(UUID.randomUUID(), "localhost", null, null),
            new TargetPlacement.Target(node, "ws-proof", null, null)));

    assertTrue(workspaceService.startWaitingLegacyRows().contains(created.id));

    Workspace adopted = read(created.id);
    assertNotNull(adopted.leaseId);
    TargetPlacement.LeaseRequest asked = placement.request(adopted.leaseId);
    String name = "qits-workspaces-runner-ws-" + created.id + "-8d45fd1d";
    assertEquals(new TargetPlacement.Adopt(name, name), asked.adopt());
    assertEquals(node, asked.pinTargetId());
    assertEquals(FakeTargetPlacement.WAITING, adopted.runtimeError, "now the lease's own detail");
  }

  /** The engine id wins over the host name, and the host name over the name. */
  @Test
  public void aLegacyRowIsPinnedByEngineIdThenHostNameThenName() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "byengine");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LegacyPlacement entry = new LegacyPlacement();
              entry.rowId = created.id;
              entry.oldRunnerId = UUID.randomUUID();
              entry.runnerName = "lab";
              entry.hostname = "lab-host";
              entry.engineId = "ENGINE-LAB";
              legacy.persist(entry);
            });
    UUID byEngine = UUID.randomUUID();
    placement.targets(
        List.of(
            new TargetPlacement.Target(UUID.randomUUID(), "lab", null, null),
            new TargetPlacement.Target(UUID.randomUUID(), "other", null, "lab-host"),
            new TargetPlacement.Target(byEngine, "third", "ENGINE-LAB", null)));

    workspaceService.beginEnsureContainer(created.id);

    assertEquals(byEngine, placement.request(read(created.id).leaseId).pinTargetId());
  }

  /**
   * An entry that names nothing of its runner (its runner row was already gone when V30 copied
   * it): no node is known to hold the volume, so the lease is asked for unpinned and adopts
   * nothing, and the entry goes.
   */
  @Test
  public void aLegacyRowWhoseRunnerRecordedNothingStartsFreshAndUnpinned() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "gone");
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LegacyPlacement entry = new LegacyPlacement();
              entry.rowId = created.id;
              entry.oldRunnerId = UUID.randomUUID();
              legacy.persist(entry);
            });

    workspaceService.beginEnsureContainer(created.id);

    TargetPlacement.LeaseRequest asked = placement.request(read(created.id).leaseId);
    assertNull(asked.adopt());
    assertNull(asked.pinTargetId());
    assertTrue(
        QuarkusTransaction.requiringNew().call(() -> legacy.findByIdOptional(created.id)).isEmpty());
  }

  // --- the reconcile ----------------------------------------------------------------------------------

  @Test
  public void theReconcileEndsARowWhoseLeaseIsGoneAndAnOrphanedLease() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "recon", false);
    Workspace queued = read(created.id);
    placement.forget(queued.leaseId);
    Lease orphan =
        new Lease(
            UUID.randomUUID(), "999999", LeaseState.QUEUED, null, null, null,
            null, null, Instant.now().minus(Duration.ofHours(1)));
    placement.seed(orphan);

    List<Long> changed = states.reconcile(Duration.ofMinutes(2), Instant.now());

    assertTrue(changed.contains(created.id), changed.toString());
    Workspace row = read(created.id);
    assertNull(row.leaseId, "a lease qits-system no longer lists is ENDED");
    assertEquals(WorkspaceRuntimeStatus.STOPPED, row.runtimeStatus);
    assertTrue(commissioner.tokensDeleted().contains(queued.commissionedTokenId));
    assertTrue(placement.calls().contains("end:" + orphan.id()), placement.calls().toString());
    assertEquals(List.of("orphan: no workspace row names it"), placement.endReasons(orphan.id()));
  }

  @Test
  public void theReconcileShowsAQueuedLeasesNewDetail() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "detail", false);
    UUID leaseId = read(created.id).leaseId;

    placement.move(leaseId, LeaseState.QUEUED, null, null, "every target is full");

    states.reconcile(Duration.ofMinutes(2), Instant.now());

    assertEquals("every target is full", listed(repoId, created.id).runtimeError());
  }

  @Test
  public void aStartRecordedWhileTheListingIsInFlightSurvivesTheReconcile() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "midlist");
    // The listing's answer was read before the start: it does not hold the new lease.
    placement.onList(() -> workspaceService.beginEnsureContainer(created.id), false);

    List<Long> changed = states.reconcile(Duration.ZERO, Instant.now());

    Workspace row = read(created.id);
    assertFalse(changed.contains(created.id), changed.toString());
    assertNotNull(row.leaseId, "the start's lease is still recorded");
    assertEquals(WorkspaceRuntimeStatus.QUEUED, row.runtimeStatus);
    assertNotNull(row.commissionedTokenId, "the start's token is kept");
    assertFalse(placement.calls().contains("end:" + row.leaseId), placement.calls().toString());
    assertEquals(LeaseState.QUEUED, placement.lease(row.leaseId).state());
  }

  @Test
  public void aLeaseListedBeforeItsRowRecordsItIsNoOrphan() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "midorphan");
    // The listing holds the new lease, but the rows were read before the start recorded it.
    placement.onList(() -> workspaceService.beginEnsureContainer(created.id), true);

    states.reconcile(Duration.ZERO, Instant.now().plusSeconds(60));

    Workspace row = read(created.id);
    assertNotNull(row.leaseId);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, row.runtimeStatus);
    assertFalse(placement.calls().contains("end:" + row.leaseId), placement.calls().toString());
  }

  @Test
  public void aRowWhoseLeaseIsUnlistedButStillHeldIsNotEnded() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "unlisted", false);
    UUID leaseId = read(created.id).leaseId;
    // The listing misses the lease (it raced past it); a direct read still finds it.
    Lease held = placement.lease(leaseId);
    placement.forget(leaseId);
    placement.onList(() -> placement.seed(held), false);

    List<Long> changed = states.reconcile(Duration.ofMinutes(2), Instant.now());

    assertFalse(changed.contains(created.id), changed.toString());
    assertEquals(leaseId, read(created.id).leaseId);
    assertTrue(placement.calls().contains("get:" + leaseId), placement.calls().toString());
  }

  // --- a live row with no lease (qits-1592) -----------------------------------------------------------

  private static final Duration GRACE = Duration.ofMinutes(5);

  /**
   * What {@code V30} left of a row a retired runner held RUNNING: still RUNNING (or PROVISIONING),
   * naming no lease, its container purged since. Past the grace with no daemon it reads STOPPED,
   * saying its container is gone; inside the grace it is left as it is.
   */
  @Test
  public void aLeaselessLiveRowWithNoDaemonStopsOnceItsGraceIsPast() throws Exception {
    String repoId = repo();
    Long running = leaselessRow(repoId, "gone-run", WorkspaceRuntimeStatus.RUNNING);
    Long provisioning = leaselessRow(repoId, "gone-prov", WorkspaceRuntimeStatus.PROVISIONING);
    Instant first = Instant.now();

    assertFalse(states.stopLeaseless(GRACE, first).contains(running), "the first sighting");
    List<Long> inside = states.stopLeaseless(GRACE, first.plus(GRACE).minusSeconds(1));
    assertFalse(inside.contains(running), inside.toString());
    assertFalse(inside.contains(provisioning), inside.toString());
    assertEquals(WorkspaceRuntimeStatus.RUNNING, read(running).runtimeStatus);
    assertEquals(WorkspaceRuntimeStatus.PROVISIONING, read(provisioning).runtimeStatus);

    List<Long> past = states.stopLeaseless(GRACE, first.plus(GRACE));

    assertTrue(past.containsAll(List.of(running, provisioning)), past.toString());
    for (Long rowId : List.of(running, provisioning)) {
      Workspace row = read(rowId);
      assertEquals(WorkspaceRuntimeStatus.STOPPED, row.runtimeStatus);
      assertTrue(row.runtimeError.startsWith("the container is gone"), row.runtimeError);
      assertEquals(WorkspaceRuntimeStatus.STOPPED, listed(repoId, rowId).runtimeStatus());
    }
  }

  /** A connected daemon says the container runs somewhere: the row stays, and its grace restarts. */
  @Test
  public void aLeaselessRunningRowWithAConnectedDaemonIsLeftAlone() throws Exception {
    String repoId = repo();
    Long rowId = leaselessRow(repoId, "still-up", WorkspaceRuntimeStatus.RUNNING);
    liveness.markLive(rowId);
    Instant first = Instant.now();

    states.stopLeaseless(GRACE, first);
    assertFalse(states.stopLeaseless(GRACE, first.plus(GRACE.multipliedBy(2))).contains(rowId));
    assertEquals(WorkspaceRuntimeStatus.RUNNING, read(rowId).runtimeStatus);

    liveness.markDead(rowId);
    Instant gone = first.plus(GRACE.multipliedBy(3));
    assertFalse(states.stopLeaseless(GRACE, gone).contains(rowId), "the grace starts over");
    assertEquals(WorkspaceRuntimeStatus.RUNNING, read(rowId).runtimeStatus);
    assertTrue(states.stopLeaseless(GRACE, gone.plus(GRACE)).contains(rowId));
    assertEquals(WorkspaceRuntimeStatus.STOPPED, read(rowId).runtimeStatus);
  }

  /** A row that holds a lease is the lease reconcile's, never this sweep's. */
  @Test
  public void aRunningRowHoldingALeaseIsUntouchedByTheLeaselessSweep() throws Exception {
    String repoId = repo();
    Workspace created = createTargetRow(repoId, "leased", false);
    update(created.id, w -> w.runtimeStatus = WorkspaceRuntimeStatus.RUNNING);
    UUID leaseId = read(created.id).leaseId;
    assertNotNull(leaseId);
    Instant first = Instant.now();

    states.stopLeaseless(GRACE, first);
    assertFalse(states.stopLeaseless(GRACE, first.plus(GRACE.multipliedBy(2))).contains(created.id));

    Workspace row = read(created.id);
    assertEquals(WorkspaceRuntimeStatus.RUNNING, row.runtimeStatus);
    assertEquals(leaseId, row.leaseId);
  }

  /** A lease-less RUNNING row is not started: a start asks for its lease, as from STOPPED. */
  @Test
  public void startOnALeaselessRunningRowAsksForALease() throws Exception {
    String repoId = repo();
    Long rowId = leaselessRow(repoId, "restart", WorkspaceRuntimeStatus.RUNNING);
    placement.clearCalls();

    workspaceService.beginEnsureContainer(rowId);

    assertEquals(1, creates(rowId), placement.calls().toString());
    Workspace row = read(rowId);
    assertEquals(WorkspaceRuntimeStatus.QUEUED, row.runtimeStatus);
    assertNotNull(row.leaseId);
    assertEquals(rowId.longValue(), placement.request(row.leaseId).rowId());
  }

  // --- the seam -----------------------------------------------------------------------------------

  @Test
  public void aDirectRowNeverReachesThePortAndKeepsItsLadder() throws Exception {
    String repoId = repo();
    Workspace created =
        workspaceService.createWorkspace(
            repoId, "direct", "master", "direct", null, false, false, true);
    rows.add(created.id);
    placement.clearCalls();
    String container = containers.containerName("direct", repoId);

    workspaceService.beginEnsureContainer(created.id);
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    assertTrue(containers.isRunning(container), "start provisioned on the platform host");
    workspaceService.stopContainer(created.id);
    assertFalse(containers.isRunning(container));
    workspaceService.deleteContainer(created.id);
    assertFalse(containers.exists(container));
    workspaceService.discardWorkspace(created.id, null, true);

    assertEquals(List.of(), placement.calls(), "a DIRECT row never reaches TargetPlacement");
  }

  @Test
  public void aTargetRowNeverReachesTheDirectLadderThroughTheManualRun() throws Exception {
    String repoId = repo();
    Workspace created = stoppedTargetRow(repoId, "routed");
    String container = containers.containerName("routed", repoId);

    assertThrows(BadRequestException.class, () -> workspaceService.ensureContainer(created.id));
    assertFalse(containers.exists(container));
  }

  @Test
  public void aRepositoryOfTargetRowsCostsNoContainerListing() throws Exception {
    String repoId = repo();
    createTargetRow(repoId, "one", false);
    createTargetRow(repoId, "two", false);

    assertEquals(2, workspaceService.listWorkspaces(repoId).size());
    assertEquals(0, containers.listingsOf(repoId), "no qits-containers listing for TARGET rows");
  }

  @Test
  public void discardingAWorkspaceOnTheDefaultBranchKeepsIt() throws Exception {
    String repoId = repo();
    Workspace onMaster =
        workspaceService.createWorkspace(repoId, "on-master", "master", "master", null, true);
    rows.add(onMaster.id);
    Workspace ordinary = createTargetRow(repoId, "ordinary", false);

    workspaceService.discardWorkspace(onMaster.id, null, true);
    workspaceService.discardWorkspace(ordinary.id, null, true);

    assertTrue(workspaceService.branchExists(repoId, "master"), "the default branch stays");
    assertFalse(workspaceService.branchExists(repoId, "ordinary"), "an own branch still goes");
  }

  // --- helpers ------------------------------------------------------------------------------------

  private String repo() throws Exception {
    String repoId = TestOrigin.create(dataDir);
    repositories.register(repoId);
    return repoId;
  }

  private Workspace createTargetRow(String repoId, String label, boolean admin) {
    Workspace created =
        workspaceService.createWorkspace(
            repoId,
            label,
            "master",
            label,
            null,
            false,
            false,
            admin,
            WorkspaceSubject.none(),
            WorkspacePlacement.TARGET);
    rows.add(created.id);
    return created;
  }

  /** A TARGET row that was created and stopped since, with its call log cleared. */
  private Workspace stoppedTargetRow(String repoId, String label) {
    Workspace created = createTargetRow(repoId, label, false);
    workspaceService.stopContainer(created.id);
    placement.clearCalls();
    return read(created.id);
  }

  /**
   * A TARGET row whose start failed as a live one does (qits-2265): its lease RUNNING on the target,
   * no daemon ever dialed home, so the row reads FAILED and still names that lease.
   */
  private Workspace failedTargetRow(String repoId, String label) throws Exception {
    Workspace created = createTargetRow(repoId, label, false);
    Workspace queued = read(created.id);
    states.observe(placement.move(queued.leaseId, LeaseState.RUNNING, UUID.randomUUID(), null, null));
    awaitStatus(created.id, WorkspaceRuntimeStatus.RUNNING);
    failAgain(created.id);
    placement.clearCalls();
    return read(created.id);
  }

  /** The row's start failed: FAILED, as the provision timeout writes it, its lease kept. */
  private void failAgain(Long rowId) {
    update(
        rowId,
        w -> {
          w.runtimeStatus = WorkspaceRuntimeStatus.FAILED;
          w.runtimeError = "no workspace-daemon dialed home within 30000ms";
        });
  }

  /** A TARGET row reading {@code status} with no lease and no target: {@code V30}'s leftover. */
  private Long leaselessRow(String repoId, String label, WorkspaceRuntimeStatus status) {
    Workspace created = createTargetRow(repoId, label, false);
    update(
        created.id,
        w -> {
          w.leaseId = null;
          w.targetId = null;
          w.runtimeStatus = status;
          w.runtimeError = null;
          w.queuedAt = null;
        });
    return created.id;
  }

  /** A scheduler pass and the slot starts it asked for, which run off the pass (qits-2265). */
  private void pass() {
    agentService.reconcile();
    agentService.awaitSlotStartsIdle();
  }

  /** Until the placement port saw {@code call}, as the slot starter makes it off the pass. */
  private void awaitCall(String call) throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (!placement.calls().contains(call) && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(placement.calls().contains(call), call + " made in time");
  }

  private AgentWorktree agentRow(UUID id) {
    return QuarkusTransaction.requiringNew().call(() -> agentRows.findById(id));
  }

  /** A turn on the agent's row, as a wait's wake or a delivery leaves it. */
  private void pending(UUID id, String text) {
    QuarkusTransaction.requiringNew().run(() -> agentRows.findById(id).pendingText = text);
  }

  private long creates(Long rowId) {
    return placement.calls().stream().filter(c -> c.equals("create:" + rowId)).count();
  }

  private void update(Long rowId, Consumer<Workspace> change) {
    QuarkusTransaction.requiringNew()
        .run(() -> change.accept(workspaceRepository.findById(rowId)));
  }

  private Workspace read(Long rowId) {
    return QuarkusTransaction.requiringNew().call(() -> workspaceRepository.findById(rowId));
  }

  private WorkspaceDto listed(String repoId, Long rowId) {
    return workspaceService.listWorkspaces(repoId).stream()
        .filter(w -> rowId.equals(w.id()))
        .findFirst()
        .orElseThrow();
  }

  /** The await removes its slot as it returns, a moment after its write. */
  private void awaitNoSlot(Long rowId) throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (provisioner.hasSlot(rowId) && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertFalse(provisioner.hasSlot(rowId), "the await removed its slot");
  }

  private void awaitStatus(Long rowId, WorkspaceRuntimeStatus wanted) throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (read(rowId).runtimeStatus != wanted && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertEquals(wanted, read(rowId).runtimeStatus, "reached in time");
  }
}
