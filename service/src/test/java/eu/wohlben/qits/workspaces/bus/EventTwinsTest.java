package eu.wohlben.qits.workspaces.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.workspaces.control.FakeRepositoryLookup;
import eu.wohlben.qits.workspaces.control.FakeWorkItemLookup;
import eu.wohlben.qits.workspaces.control.WorkItemLookup;
import eu.wohlben.qits.workspaces.events.AgentPlaced;
import eu.wohlben.qits.workspaces.events.AgentStopped;
import eu.wohlben.qits.workspaces.events.DeskWaitClosed;
import eu.wohlben.qits.workspaces.events.WorkspaceStarted;
import eu.wohlben.qits.workspaces.wiring.IdpUserNames;
import eu.wohlben.qits.workspaces.wiring.IdpUserSubjects;
import jakarta.ws.rs.ProcessingException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** qits-2953: the readable twins an event gets on its way to the bus. */
class EventTwinsTest {

  static final String REPO = "11111111-1111-7111-8111-111111111111";
  static final String WORK = "22222222-2222-7222-8222-222222222222";
  static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
  static final String ANNA = "0e6b4f39-6f0e-4a55-9a1e-0c3a1e7c2a11";

  FakeRepositoryLookup repositories = new FakeRepositoryLookup();
  FakeWorkItemLookup workItems = new FakeWorkItemLookup();
  EventTwins twins = new EventTwins();
  FakeIdp idp = new FakeIdp();

  @BeforeEach
  void wire() {
    twins.repositories = repositories;
    twins.workItems = workItems;
    twins.clock = Clock.fixed(T0, ZoneOffset.UTC);
    twins.userNames =
        IdpUserNames.over(
            idp.client(), () -> Optional.of("Bearer t"), Clock.fixed(T0, ZoneOffset.UTC));
    idp.answer = List.of(new IdpUserSubjects.SubjectView(ANNA, "anna"));
    repositories.registerNamed(REPO, "main", "qits-qits");
    workItems.add(new WorkItemLookup.WorkItem(WORK, "qits-2909", "EPIC", "qits"));
  }

  @Test
  void anAgentEventGetsItsRepositoryNameAndItsWorkItemsQualifiedId() {
    AgentPlaced placed = (AgentPlaced) twins.fill(new AgentPlaced("agent-1", WORK, "7", REPO, T0));
    assertEquals("qits-qits", placed.repoName());
    assertEquals("qits-2909", placed.workQualifiedId());
    assertEquals(REPO, placed.repositoryId(), "the id stays beside its twin");
    assertEquals(WORK, placed.workId());
  }

  @Test
  void theEventKeepsItsIdentity() {
    AgentPlaced original = new AgentPlaced("agent-1", WORK, "7", REPO, T0);
    assertEquals(original.eventId(), twins.fill(original).eventId());
  }

  @Test
  void aWorkspaceEventGetsItsRepositoryName() {
    WorkspaceStarted started = (WorkspaceStarted) twins.fill(new WorkspaceStarted("7", REPO, T0));
    assertEquals("qits-qits", started.repoName());
  }

  @Test
  void anUnknownRepositoryOrItemLeavesTheTwinOutAndTheEventIsStillPublished() {
    AgentPlaced placed =
        (AgentPlaced) twins.fill(new AgentPlaced("agent-1", "unknown-work", "7", "unknown", T0));
    assertNull(placed.repoName());
    assertNull(placed.workQualifiedId());
  }

  @Test
  void anUnreachableRegistryCostsTheTwinNotTheEvent() {
    repositories.findOutage(true);
    AgentPlaced placed = (AgentPlaced) twins.fill(new AgentPlaced("agent-1", WORK, "7", REPO, T0));
    assertNull(placed.repoName());
    assertEquals("qits-2909", placed.workQualifiedId());
  }

  @Test
  void aNameIsKeptForTheTtlAndAskedAgainAfterIt() {
    twins.fill(new AgentPlaced("agent-1", WORK, "7", REPO, T0));
    repositories.registerNamed(REPO, "main", "qits-renamed");
    AgentPlaced cached = (AgentPlaced) twins.fill(new AgentPlaced("agent-1", WORK, "7", REPO, T0));
    assertEquals("qits-qits", cached.repoName());

    twins.clock = Clock.fixed(T0.plus(EventTwins.TTL).plusSeconds(1), ZoneOffset.UTC);
    AgentPlaced renamed = (AgentPlaced) twins.fill(new AgentPlaced("agent-1", WORK, "7", REPO, T0));
    assertEquals("qits-renamed", renamed.repoName());
  }

  @Test
  void anEventWithNoTwinPassesThroughUntouched() {
    QitsEvent closed =
        new DeskWaitClosed(null, "wait-1", "qits", "label", "MATCHED", null, null, null, T0);
    assertSame(closed, twins.fill(closed));
  }

  @Test
  void aPersonWhoStoppedAnAgentIsNamedByTheirUsername() {
    AgentStopped stopped =
        (AgentStopped) twins.fill(new AgentStopped("agent-1", WORK, "7", REPO, ANNA, "RUNNING", T0));
    assertEquals("anna", stopped.byName());
    assertEquals(ANNA, stopped.by(), "the principal stays beside its twin");
    assertEquals("qits-qits", stopped.repoName());
    assertEquals("qits-2909", stopped.workQualifiedId());
    assertEquals(List.of("Bearer t"), idp.calls);
  }

  @Test
  void anAgentsClientIdPassesThroughUnasked() {
    AgentStopped stopped =
        (AgentStopped)
            twins.fill(
                new AgentStopped("agent-1", WORK, "7", REPO, "tok-agent-x", "RUNNING", T0));
    assertEquals("tok-agent-x", stopped.byName());
    assertEquals(List.of(), idp.calls);
  }

  @Test
  void anIdpOutageLeavesTheNameOutAndTheEventIsStillPublished() {
    idp.failing = true;
    AgentStopped original = new AgentStopped("agent-1", WORK, "7", REPO, ANNA, "RUNNING", T0);
    AgentStopped stopped = (AgentStopped) twins.fill(original);
    assertNull(stopped.byName());
    assertEquals(original.eventId(), stopped.eventId());
    assertEquals(ANNA, stopped.by());
    assertEquals("qits-qits", stopped.repoName(), "the other twins are still filled");
  }

  @Test
  void anUnknownCallerLeavesTheNameOut() {
    AgentStopped stopped =
        (AgentStopped) twins.fill(new AgentStopped("agent-1", WORK, "7", REPO, null, "RUNNING", T0));
    assertNull(stopped.byName());
    assertEquals(List.of(), idp.calls);
  }

  static final class FakeIdp {
    /**
     * A lambda, never a class implementing the {@code @Path} interface: Quarkus would serve such a
     * class as an endpoint of this application.
     */
    IdpUserSubjects client() {
      return this::listUserSubjects;
    }

    List<IdpUserSubjects.SubjectView> answer = List.of();
    boolean failing;
    final List<String> calls = new ArrayList<>();

    List<IdpUserSubjects.SubjectView> listUserSubjects(String authorization) {
      calls.add(authorization);
      if (failing) {
        throw new ProcessingException("idp unreachable");
      }
      return answer;
    }
  }
}
