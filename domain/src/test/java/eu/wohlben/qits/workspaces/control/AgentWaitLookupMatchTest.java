package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.selection.EventSelection;
import eu.wohlben.qits.eventstream.selection.EventSelection.Condition;
import eu.wohlben.qits.workspaces.dto.AgentWaitDto;
import eu.wohlben.qits.workspaces.entity.AgentWait;
import eu.wohlben.qits.workspaces.entity.AgentWaitState;
import eu.wohlben.qits.workspaces.entity.AgentWorktree;
import eu.wohlben.qits.workspaces.events.AgentWaitChanged;
import eu.wohlben.qits.workspaces.events.AgentWaitClosed;
import eu.wohlben.qits.workspaces.events.DeskWaitClosed;
import eu.wohlben.qits.workspaces.persistence.AgentWaitRepository;
import eu.wohlben.qits.workspaces.persistence.AgentWorktreeRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A looked-up target state closes the wait (qits-1668): a wait on a subject that reached what it
 * waits for longer ago than the look-back reaches is MATCHED by its lookup — at declaration, and on
 * a later lookup — with a wake that names no event; a final state the wait does not wait for breaks
 * it (qits-1961, {@code AgentWaitBreakTest}); a desk's wait records its subject, is looked up under its own project and announces its
 * close. The event log ({@link FakeRecentEvents}) is left empty, so the look-back replays nothing
 * and only the lookup can fire a wait here.
 */
@QuarkusTest
public class AgentWaitLookupMatchTest {

  @Inject AgentWaits waits;
  @Inject FakeWaitSubjectResolver resolver;
  @Inject AgentWorktreeRepository agents;
  @Inject AgentWaitRepository waitRows;
  @Inject FakeAgentWaitingReporter reporter;
  @Inject RecordingLifecycleAnnouncer announced;
  @Inject AgentService agentService;

  /** {@code qits wait ci-run}'s shape: the run ending either way. */
  private static EventSelection runEnds(String runId) {
    return new EventSelection(
        "BuildStatusChanged",
        List.of("SUCCESS", "FAILED").stream()
            .map(status -> List.of(Condition.exact("runId", runId), Condition.exact("status", status)))
            .toList());
  }

  /** {@code qits wait release-request}'s shape: one group per end state, each naming the request. */
  private static EventSelection requestEnds(String qualifiedId) {
    return new EventSelection(
        "ReleaseRequestStateChanged",
        List.of("FINALIZED", "REJECTED").stream()
            .map(
                state ->
                    List.of(
                        Condition.exact("releaseRequestQualifiedId", qualifiedId),
                        Condition.exact("state", state)))
            .toList());
  }

  private UUID agent() {
    UUID id = UUID.randomUUID();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              AgentWorktree row = new AgentWorktree();
              row.id = id;
              row.repositoryId = "lookup-wrapper";
              row.workId = "w-lookup-" + id.toString().substring(0, 8);
              row.wrapperBranch = "ticket/" + row.workId;
              row.createdAt = Instant.now();
              row.gitRefs = "[]";
              row.commissionedTokenSubject = "tok-workspace-agent-" + id;
              agents.persist(row);
            });
    return id;
  }

  private AgentWorktree row(UUID id) {
    return QuarkusTransaction.requiringNew().call(() -> agents.findById(id));
  }

  private AgentWait waitRow(String id) {
    return QuarkusTransaction.requiringNew().call(() -> waitRows.findById(UUID.fromString(id)));
  }

  private List<AgentWaitClosed> closesOf(String waitId) {
    return announced.of(AgentWaitClosed.class, e -> e.waitId().equals(waitId));
  }

  @Test
  void aRunThatSucceededBeforeTheDeclarationMatchesTheWaitAtOnce() {
    UUID id = agent();
    String run = UUID.randomUUID().toString();
    // An hour before the declaration: far beyond the look-back.
    Instant finishedAt = Instant.now().minus(Duration.ofHours(1)).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
    resolver.answer(run, new WaitSubjectResolver.Resolved(run, null, "SUCCESS", finishedAt, null));
    try {
      AgentWaitDto wait = waits.create(id, "run done", runEnds(run), Duration.ofHours(1));

      assertEquals(AgentWaitState.MATCHED, wait.state());
      assertNull(wait.matchedEventId(), "no event matched it");
      assertNotNull(wait.closedAt());
      assertEquals("SUCCESS", wait.subjectState());

      String turn = row(id).pendingText;
      assertNotNull(turn);
      String since = AgentAttention.HH_MM.format(finishedAt);
      assertTrue(turn.startsWith("Your wait \"run done\" matched when its subject was looked up"), turn);
      assertTrue(
          turn.contains("run " + run.substring(0, 8) + " is already SUCCESS since " + since + " UTC"), turn);
      assertFalse(turn.contains(run.substring(9)), "the run is named by its first eight characters: " + turn);
      assertEquals(turn.indexOf("Your wait"), turn.lastIndexOf("Your wait"), "one wake: " + turn);

      List<AgentWaitClosed> closes = closesOf(wait.id());
      assertEquals(1, closes.size());
      assertEquals(AgentWaitClosed.MATCHED, closes.get(0).state());
      assertNull(closes.get(0).matchedEventId());
      List<AgentWaitChanged> changed = announced.of(AgentWaitChanged.class, e -> e.waitId().equals(wait.id()));
      assertEquals(1, changed.size());
      assertEquals("SUCCESS", changed.get(0).subjectState());

      List<FakeAgentWaitingReporter.Report> reports = reporter.reportsFor(row(id).workId);
      FakeAgentWaitingReporter.Report last = reports.get(reports.size() - 1);
      assertFalse(last.waiting());
      assertEquals(AgentWaits.CAUSE_MATCHED, last.cause());

      // A later lookup of a closed wait closes nothing again.
      assertFalse(waits.resolveSubject(UUID.fromString(wait.id())));
      assertEquals(1, closesOf(wait.id()).size());
      assertEquals(turn, row(id).pendingText);
    } finally {
      resolver.forget(run);
    }
  }

  @Test
  void aLaterLookupThatFindsATargetStateMatchesTheWait() {
    UUID id = agent();
    String run = UUID.randomUUID().toString();
    Instant startedAt = Instant.parse("2026-10-29T08:00:00Z");
    resolver.answer(run, new WaitSubjectResolver.Resolved(run, null, "RUNNING", startedAt, null));
    try {
      AgentWaitDto wait = waits.create(id, null, runEnds(run), null);
      assertEquals(AgentWaitState.OPEN, wait.state());
      assertEquals("RUNNING", wait.subjectState());
      assertNull(row(id).pendingText);
      assertTrue(closesOf(wait.id()).isEmpty());

      // A resolved wait is not among a pass's (resolveUnresolved): its next lookup is a direct one.
      Instant finishedAt = Instant.parse("2026-10-29T08:20:00Z");
      resolver.answer(run, new WaitSubjectResolver.Resolved(run, null, "FAILED", finishedAt, null));
      assertTrue(waits.resolveSubject(UUID.fromString(wait.id())));

      AgentWait closed = waitRow(wait.id());
      assertEquals(AgentWaitState.MATCHED, closed.state);
      assertNull(closed.matchedEventId);
      assertEquals("FAILED", closed.subjectState);
      String turn = row(id).pendingText;
      assertTrue(turn.contains("is already FAILED since 08:20 UTC"), turn);
      assertEquals(1, closesOf(wait.id()).size());
    } finally {
      resolver.forget(run);
    }
  }

  @Test
  void aPassThatLooksUpAFailedLookupAgainMatchesTheWait() {
    UUID id = agent();
    String run = UUID.randomUUID().toString();
    resolver.fail(run, "qits-ci did not answer.");
    try {
      AgentWaitDto wait = waits.create(id, null, runEnds(run), null);
      assertEquals(AgentWaitState.OPEN, wait.state());
      assertEquals("qits-ci did not answer.", wait.subjectError());

      // The pass (subject-retry-every is PT0S here) asks again, and the run has ended.
      resolver.answer(run, new WaitSubjectResolver.Resolved(run, null, "SUCCESS", null, null));
      waits.resolveUnresolved();

      AgentWait closed = waitRow(wait.id());
      assertEquals(AgentWaitState.MATCHED, closed.state);
      assertNull(closed.subjectError);
      String turn = row(id).pendingText;
      // No stateAt from the provider: no "since".
      assertTrue(turn.contains("is already SUCCESS, as looked up."), turn);
      assertEquals(1, closesOf(wait.id()).size());
    } finally {
      resolver.forget(run);
    }
  }

  @Test
  void aFinalStateTheWaitDoesNotWaitForBreaksItAndCommentsStayOpen() {
    UUID id = agent();
    String item = "qits-" + UUID.randomUUID();
    EventSelection verified =
        EventSelection.of(
            "EntityTransitioned",
            Condition.exact("entities[].entityId", item),
            Condition.exact("entities[].status", "VERIFIED"));
    resolver.answer(
        item, new WaitSubjectResolver.Resolved(UUID.randomUUID().toString(), item, "DROPPED", Instant.now(), null));
    String entity = "e-" + UUID.randomUUID();
    // Comments have no state: whatever a lookup says, it never closes their wait.
    resolver.answer(
        entity, new WaitSubjectResolver.Resolved(UUID.randomUUID().toString(), null, "VERIFIED", Instant.now(), null));
    try {
      AgentWaitDto wait = waits.create(id, null, verified, null);
      assertEquals("WORK_ITEM", wait.subjectKind());
      // It never will be VERIFIED: BROKEN since qits-1961, where it used to stay OPEN for attention.
      assertEquals(AgentWaitState.BROKEN, wait.state());
      assertEquals("DROPPED", wait.subjectState());

      AgentWaitDto comments =
          waits.create(id, null, EventSelection.of("EntityCommented", Condition.exact("entityId", entity)), null);
      assertEquals("COMMENTS", comments.subjectKind());
      assertEquals(AgentWaitState.OPEN, comments.state());

      assertTrue(row(id).pendingText.contains("(BROKEN): " + item + " is DROPPED"), row(id).pendingText);
      assertEquals(AgentWaitClosed.BROKEN, closesOf(wait.id()).get(0).state());
      assertTrue(closesOf(comments.id()).isEmpty());
    } finally {
      resolver.forget(item);
      resolver.forget(entity);
    }
  }

  @Test
  void aDeskWaitOnAFinalizedRequestMatchesAtOnceAndAnnouncesItsClose() {
    UUID project = UUID.randomUUID();
    String request = "qits-x-rr-" + UUID.randomUUID();
    Instant finalizedAt = Instant.parse("2026-10-29T07:05:00Z");
    resolver.answer(
        request,
        new WaitSubjectResolver.Resolved(UUID.randomUUID().toString(), request, "FINALIZED", finalizedAt, null));
    try {
      AgentWaitDto wait = waits.createForDesk(project, "rr ends", requestEnds(request), null, null);

      assertEquals(AgentWaitState.MATCHED, wait.state());
      assertNull(wait.matchedEventId());
      AgentWait row = waitRow(wait.id());
      assertEquals("RELEASE_REQUEST", row.subjectKind);
      assertEquals(request, row.subjectRef);
      assertEquals("[\"FINALIZED\",\"REJECTED\"]", row.targetStates);
      assertEquals("FINALIZED", row.subjectState);
      assertNotNull(row.closedEventId);
      // Under the desk's own project: there is no agent, and no repository, to find one from.
      assertEquals(List.of("RELEASE_REQUEST " + request + " " + project), resolver.lookupsOf(request));

      List<DeskWaitClosed> events = announced.of(DeskWaitClosed.class, e -> e.waitId().equals(wait.id()));
      assertEquals(1, events.size());
      DeskWaitClosed event = events.get(0);
      assertEquals("MATCHED", event.state());
      assertNull(event.matchedEventId());
      assertEquals(project.toString(), event.projectId());
      assertTrue(
          event.turn().contains(request + " is already FINALIZED since 07:05 UTC"), event.turn());
      // A desk announces none of the agent wait events.
      assertTrue(announced.of(AgentWaitChanged.class, e -> e.waitId().equals(wait.id())).isEmpty());
      assertTrue(closesOf(wait.id()).isEmpty());
    } finally {
      resolver.forget(request);
    }
  }

  /**
   * Stage the scheduler's lookup of the wait on {@code ref} against its declare's (qits-2508): the
   * declare's lookup, once counted, starts the scheduler's call for the same wait on a second
   * thread and gives it a bounded chance to ask too before it answers. The second thread calls
   * {@code resolveSubject} for that one wait — what {@code resolveUnresolved} calls for each wait
   * it selects — because a pass pages its due waits oldest first, and the module's other tests
   * leave enough never-resolved waits behind that a new one may not be among the page.
   */
  private AtomicReference<Future<?>> raceTheSchedulerOn(String ref, ExecutorService scheduler) {
    AtomicReference<Future<?>> pass = new AtomicReference<>();
    resolver.onceOnResolve(
        ref,
        () -> {
          UUID waitId =
              QuarkusTransaction.requiringNew()
                  .call(() -> waitRows.find("subjectRef", ref).firstResult().id);
          Future<?> started = scheduler.submit(() -> waits.resolveSubject(waitId));
          pass.set(started);
          long deadline = System.nanoTime() + Duration.ofMillis(1500).toNanos();
          while (System.nanoTime() < deadline && !started.isDone() && resolver.lookupsOf(ref).size() < 2) {
            try {
              Thread.sleep(10);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              return;
            }
          }
        });
    return pass;
  }

  private static void join(AtomicReference<Future<?>> pass) throws Exception {
    assertNotNull(pass.get(), "the declare's lookup started the scheduler's");
    pass.get().get(30, TimeUnit.SECONDS);
  }

  @Test
  void aDeskWaitsLookupIsNotRepeatedByAConcurrentSchedulerPass() throws Exception {
    UUID project = UUID.randomUUID();
    String request = "qits-x-rr-" + UUID.randomUUID();
    resolver.answer(
        request,
        new WaitSubjectResolver.Resolved(UUID.randomUUID().toString(), request, "FINALIZED", Instant.now(), null));
    ExecutorService scheduler = Executors.newSingleThreadExecutor();
    try {
      AtomicReference<Future<?>> pass = raceTheSchedulerOn(request, scheduler);
      AgentWaitDto wait = waits.createForDesk(project, "rr ends", requestEnds(request), null, null);
      join(pass);

      assertEquals(AgentWaitState.MATCHED, waitRow(wait.id()).state);
      assertEquals(1, resolver.lookupsOf(request).size(), "one lookup: " + resolver.lookupsOf(request));
      assertEquals(1, announced.of(DeskWaitClosed.class, e -> e.waitId().equals(wait.id())).size());
    } finally {
      scheduler.shutdownNow();
      resolver.forget(request);
    }
  }

  @Test
  void anAgentWaitsLookupIsNotRepeatedByAConcurrentSchedulerPass() throws Exception {
    UUID id = agent();
    String run = UUID.randomUUID().toString();
    resolver.answer(run, new WaitSubjectResolver.Resolved(run, null, "SUCCESS", Instant.now(), null));
    ExecutorService scheduler = Executors.newSingleThreadExecutor();
    try {
      AtomicReference<Future<?>> pass = raceTheSchedulerOn(run, scheduler);
      AgentWaitDto wait = waits.create(id, "run done", runEnds(run), Duration.ofHours(1));
      join(pass);

      assertEquals(AgentWaitState.MATCHED, waitRow(wait.id()).state);
      assertEquals(1, resolver.lookupsOf(run).size(), "one lookup: " + resolver.lookupsOf(run));
      assertEquals(1, closesOf(wait.id()).size());
    } finally {
      scheduler.shutdownNow();
      resolver.forget(run);
    }
  }

  /**
   * The pass's {@code askedAfter} against a lookup that committed after the pass selected the wait
   * (qits-2508), staged step by step on this thread: each step starts once the previous lookup has
   * returned, and {@code resolveSubject} returns only after its write committed. It runs between
   * scheduler passes (qits-2964): any door that wakes an agent kicks a pass, and every pass looks
   * up the due waits — this one, once backdated, the oldest of them — so a pass in flight was a
   * third caller that looked it up first and left the staged lookup nothing to ask.
   */
  @Test
  void aPassThatSelectedAWaitBeforeAnotherLookupCommittedDoesNotAskAgain() {
    UUID id = agent();
    String run = UUID.randomUUID().toString();
    resolver.answer(run, new WaitSubjectResolver.Resolved(run, null, "RUNNING", Instant.now(), null));
    try {
      agentService.betweenPasses(
          () -> {
            AgentWaitDto wait = waits.create(id, null, runEnds(run), null);
            UUID waitId = UUID.fromString(wait.id());
            assertEquals(1, resolver.lookupsOf(run).size());
            backdate(waitId);

            // The pass selects it (findOpenDue) and has not got to it yet…
            Instant seen = waitRow(wait.id()).subjectResolvedAt;
            // …when another caller looks it up and commits…
            assertTrue(waits.resolveSubject(waitId));
            assertEquals(2, resolver.lookupsOf(run).size());
            // …so the pass, entering after that commit, does not ask again (qits-2508).
            assertFalse(waits.resolveSubject(waitId, AgentWaits.askedAfter(seen)));
            assertEquals(2, resolver.lookupsOf(run).size(), resolver.lookupsOf(run).toString());

            // With nothing in between, the pass's lookup is a lookup.
            backdate(waitId);
            assertTrue(
                waits.resolveSubject(waitId, AgentWaits.askedAfter(waitRow(wait.id()).subjectResolvedAt)));
            assertEquals(3, resolver.lookupsOf(run).size());
            assertEquals(AgentWaitState.OPEN, waitRow(wait.id()).state);
            return null;
          });
    } finally {
      resolver.forget(run);
    }
  }

  private void backdate(UUID waitId) {
    QuarkusTransaction.requiringNew()
        .run(() -> waitRows.findById(waitId).subjectResolvedAt = Instant.now().minus(Duration.ofDays(1)));
  }

  @Test
  void aDeskWaitWhoseRequestIsStillOpenStaysOpen() {
    UUID project = UUID.randomUUID();
    String request = "qits-x-rr-" + UUID.randomUUID();
    resolver.answer(
        request,
        new WaitSubjectResolver.Resolved(UUID.randomUUID().toString(), request, "PENDING", Instant.now(), null));
    try {
      AgentWaitDto wait = waits.createForDesk(project, null, requestEnds(request), null, null);
      assertEquals(AgentWaitState.OPEN, wait.state());
      assertEquals("PENDING", wait.subjectState());
      assertTrue(announced.of(DeskWaitClosed.class, e -> e.waitId().equals(wait.id())).isEmpty());
      assertTrue(announced.of(AgentWaitChanged.class, e -> e.waitId().equals(wait.id())).isEmpty());
    } finally {
      resolver.forget(request);
    }
  }
}
