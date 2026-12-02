package eu.wohlben.qits.workspaces.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.workspaces.control.FakeRepositoryLookup;
import eu.wohlben.qits.workspaces.control.FakeWorkItemLookup;
import eu.wohlben.qits.workspaces.control.WorkItemLookup;
import eu.wohlben.qits.workspaces.events.AgentPlaced;
import eu.wohlben.qits.workspaces.events.DeskWaitClosed;
import eu.wohlben.qits.workspaces.events.WorkspaceStarted;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** qits-2953: the readable twins an event gets on its way to the bus. */
class EventTwinsTest {

  static final String REPO = "11111111-1111-7111-8111-111111111111";
  static final String WORK = "22222222-2222-7222-8222-222222222222";
  static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

  FakeRepositoryLookup repositories = new FakeRepositoryLookup();
  FakeWorkItemLookup workItems = new FakeWorkItemLookup();
  EventTwins twins = new EventTwins();

  @BeforeEach
  void wire() {
    twins.repositories = repositories;
    twins.workItems = workItems;
    twins.clock = Clock.fixed(T0, ZoneOffset.UTC);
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
}
