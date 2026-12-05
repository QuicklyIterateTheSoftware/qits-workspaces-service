package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.selection.EventSelection;
import eu.wohlben.qits.eventstream.selection.EventSelection.Condition;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link EventPayloadCatalog#refusal}: which wait paths can never match their event (qits-1849), and
 * which the evaluator can match and so must stay admitted.
 */
class EventPayloadCatalogTest {

  private static final EventPayloadCatalog CATALOG = EventPayloadCatalog.shipped();

  private static Optional<String> check(String event, Condition... group) {
    return CATALOG.refusal(EventSelection.of(event, group));
  }

  private static String refused(String event, Condition... group) {
    Optional<String> reason = check(event, group);
    assertTrue(reason.isPresent(), "expected a refusal for " + List.of(group));
    return reason.get();
  }

  private static void admitted(String event, Condition... group) {
    assertEquals(Optional.empty(), check(event, group), "expected " + List.of(group) + " admitted");
  }

  @Test
  void anUnknownFieldIsRefusedWithTheClosestAndEveryField() {
    String reason = refused("BuildStatusChanged", Condition.exact("repositoryName", "x"));
    assertEquals(
        "BuildStatusChanged carries no field 'repositoryName'; did you mean 'repoName'? Its fields:"
            + " branch, commitSha, phase, previousStatus, projectId, releaseRequestId,"
            + " releaseRequestQualifiedId, repoId, repoName, runId, status.",
        reason);
  }

  @Test
  void theHintPrefersACaseOnlyDifferenceThenTheSmallestEdit() {
    assertTrue(refused("BuildStatusChanged", Condition.exact("RunId", "1")).contains("did you mean 'runId'?"));
    assertTrue(refused("BuildStatusChanged", Condition.exact("stauts", "1")).contains("did you mean 'status'?"));
    assertTrue(
        refused("BuildStatusChanged", Condition.exact("sha", "1")).contains("did you mean 'commitSha'?"),
        "one name containing the other");
    assertTrue(
        refused("ReleaseRequestStateChanged", Condition.exact("repositoryId", "1"))
            .contains("did you mean 'repoId'?"),
        "an abbreviation");
    String none = refused("BuildStatusChanged", Condition.exact("zzzzzzzz", "1"));
    assertTrue(!none.contains("did you mean"), none);
  }

  @Test
  void theEnvelopeFieldsAreNoPayloadField() {
    String reason = refused("AgentRemoved", Condition.exists("occurredAt"));
    assertTrue(reason.startsWith("AgentRemoved carries no field 'occurredAt' (occurredAt rides the envelope"), reason);
    refused("AgentRemoved", Condition.exact("eventId", "e"));
  }

  @Test
  void anUnknownFieldInsideAListElementNamesThatElementsFields() {
    String reason = refused("EntityTransitioned", Condition.exact("entities[].state", "DONE"));
    assertTrue(
        reason.startsWith(
            "EntityTransitioned carries no field 'entities[].state'; did you mean 'entities[].status'?"
                + " The fields of 'entities[]': archetype, changedBy, changedByName, entityId,"),
        reason);
  }

  @Test
  void bracketsOnAFieldThatIsNoListAreRefused() {
    assertTrue(refused("BuildStatusChanged", Condition.exact("status[]", "x")).contains("is not a list"));
  }

  @Test
  void descendingBelowASingleValueIsRefused() {
    String reason = refused("BuildStatusChanged", Condition.exact("status.x", "y"));
    assertTrue(reason.contains("'status' is a single value"), reason);
    assertTrue(
        refused("ReleaseRequestStateChanged", Condition.exact("branches[].name", "b"))
            .contains("'branches[]' is a single value"));
  }

  @Test
  void passingThroughAListWithoutBracketsIsRefused() {
    String reason = refused("EntityTransitioned", Condition.exact("entities.status", "DONE"));
    assertTrue(reason.contains("write 'entities[].status'"), reason);
  }

  @Test
  void comparingAWholeListIsRefusedWithAHintToItsElements() {
    String scalars = refused("ReleaseRequestStateChanged", Condition.exact("branches", "ticket/x"));
    assertTrue(scalars.contains("write 'branches[]'"), scalars);
    String objects = refused("EntityTransitioned", Condition.prefix("entities", "x"));
    assertTrue(objects.contains("'entities[].<field>' (archetype, "), objects);
    String elements = refused("EntityTransitioned", Condition.exact("entities[]", "x"));
    assertTrue(elements.contains("is an object"), elements);
  }

  @Test
  void presenceHoldsOnEveryDeclaredFieldIncludingABareList() {
    admitted("EntityTransitioned", Condition.absent("entities"));
    admitted("EntityTransitioned", Condition.exists("entities"));
    admitted("EntityTransitioned", Condition.exists("entities[]"));
    admitted("EntityTransitioned", Condition.absent("entities[].parentId"));
    admitted("AgentRemoved", Condition.absent("discardedBy"));
    admitted("BuildStatusChanged", Condition.exists("releaseRequestQualifiedId"));
  }

  @Test
  void listElementsAreReachedWithBrackets() {
    admitted("ReleaseRequestStateChanged", Condition.exact("branches[]", "ticket/qits-1849"));
    admitted("EntityCommented", Condition.exact("mentions[]", "desk"));
    admitted("AgentWaitOpened", Condition.prefix("targetStates[]", "FIN"));
    admitted(
        "EntityTransitioned",
        Condition.exact("entities[].entityId", "e"),
        Condition.exact("entities[].status", "VERIFIED"));
  }

  /** What the CLI's presets write, and what {@link WaitSubjects} reads, must stay admitted. */
  @Test
  void thePresetPathsAreAdmitted() {
    admitted(
        "ReleaseRequestStateChanged",
        Condition.exact("releaseRequestQualifiedId", "qits-qits-rr-1"),
        Condition.exact("state", "FINALIZED"));
    admitted("ReleaseRequestStateChanged", Condition.exact("releaseRequestId", "r"));
    admitted("BuildStatusChanged", Condition.exact("runId", "r"), Condition.exact("status", "SUCCESS"));
    admitted("BuildSuccessful", Condition.exact("runId", "r"));
    admitted("BuildFailed", Condition.exact("runId", "r"));
    admitted("EntityCommented", Condition.exact("entityId", "e"), Condition.exact("changedBy", "s"));
    admitted(
        "BranchDeliveryChanged",
        Condition.exact("branch", "ticket/x"),
        Condition.exact("repository", "r"),
        Condition.exact("step", "LIVE"),
        Condition.exact("everywhere", "LIVE"));
    admitted("AgentRemoved", Condition.exact("agentId", "a"));
    admitted("SCMRelease", Condition.exact("repositoryName", "qits-qits"));
  }

  @Test
  void everyGroupIsChecked() {
    EventSelection selection =
        new EventSelection(
            "BuildStatusChanged",
            List.of(
                List.of(Condition.exact("runId", "r")),
                List.of(Condition.exact("runId", "r"), Condition.exact("repositoryName", "x"))));
    assertTrue(CATALOG.refusal(selection).orElseThrow().contains("'repositoryName'"));
  }

  /** qits-1964: an event the catalog does not name is refused, not a wait that never matches. */
  @Test
  void anEventTheCatalogDoesNotNameIsRefused() {
    assertEquals(
        "'SomeoneElsesEvent' is not an event the platform publishes. A new event needs an entry in"
            + " event-fields.json first.",
        refused("SomeoneElsesEvent", Condition.exact("anything.at[].all", "x")));
    assertTrue(CATALOG.refusal(EventSelection.of("SomethingElseEntirely")).isPresent());
    String shortName = CATALOG.refusal(EventSelection.of("X")).orElseThrow();
    assertTrue(!shortName.contains("did you mean"), shortName);
    assertEquals(Optional.empty(), CATALOG.refusal(EventSelection.of("BuildStatusChanged")));
  }

  @Test
  void aMisspelledEventNamesTheClosestEvent() {
    assertEquals(
        "'ReleaseReqeustChanged' is not an event the platform publishes; did you mean"
            + " 'ReleaseRequestChanged'? A new event needs an entry in event-fields.json first.",
        refused("ReleaseReqeustChanged", Condition.exact("releaseRequestQualifiedId", "x")));
  }

  /** qits-1964: ReleaseRequestChanged was uncatalogued, so {@code qualifiedId} waited forever. */
  @Test
  void releaseRequestChangedIsChecked() {
    assertTrue(
        refused("ReleaseRequestChanged", Condition.exact("qualifiedId", "qits-qits-rr-1"))
            .startsWith(
                "ReleaseRequestChanged carries no field 'qualifiedId'; did you mean"
                    + " 'releaseRequestQualifiedId'?"));
    admitted("ReleaseRequestChanged", Condition.exact("releaseRequestQualifiedId", "qits-qits-rr-1"));
    admitted("ReleaseRequestChanged", Condition.exact("downstreamTechnicalComponents[]", "qits-ci"));
  }

  /** Nested records in another repository's event are objects inside a list. */
  @Test
  void deploymentActivesNavigationIsAListOfObjects() {
    admitted("DeploymentActive", Condition.exact("navigation[].slot", "main"));
    admitted("TargetLeaseChanged", Condition.exact("oomScope", "node"));
    assertTrue(
        refused("DeploymentActive", Condition.exact("endpoints[].upstreamport", "80"))
            .contains("did you mean 'endpoints[].upstreamPort'?"));
  }

  /** qits-1979: qits-network-access's PeerRegistered, transcribed by hand like qits-edge's below. */
  @Test
  void peerRegisteredIsChecked() {
    admitted(
        "PeerRegistered",
        Condition.exact("kind", "NODE"),
        Condition.exact("targetId", "t"));
    assertTrue(
        refused("PeerRegistered", Condition.exact("peerLabel", "x"))
            .contains("did you mean 'peerName'?"));
  }

  /**
   * qits-2235: NamedAgentStateChanged was uncatalogued, so a wait on the UI builder's state was a
   * 400.
   */
  @Test
  void namedAgentStateChangedIsChecked() {
    admitted(
        "NamedAgentStateChanged",
        Condition.exact("agentName", "ui-builder"),
        Condition.exact("state", "IDLE"));
    admitted("NamedAgentStateChanged", Condition.exact("projectId", "p"));
    admitted("NamedAgentStateChanged", Condition.exists("commandId"));
    assertTrue(
        refused("NamedAgentStateChanged", Condition.exact("name", "ui-builder"))
            .contains("did you mean 'state'?"));
  }

  /**
   * qits-2603: ProjectAgentChanged and EntityAssigned were uncatalogued, so a wait on a project
   * agent's state or an assignment was a 400.
   */
  @Test
  void projectAgentChangedIsChecked() {
    admitted(
        "ProjectAgentChanged",
        Condition.exact("agentName", "developer"),
        Condition.exact("reportedState", "IDLE"));
    admitted("ProjectAgentChanged", Condition.exact("generation", "2"));
    admitted("ProjectAgentChanged", Condition.exact("projectSlug", "qits"));
    assertTrue(
        refused("ProjectAgentChanged", Condition.exact("name", "developer"))
            .contains("did you mean 'agentName'?"));
  }

  @Test
  void entityAssignedIsChecked() {
    admitted("EntityAssigned", Condition.exact("assignee", "a"));
    admitted("EntityAssigned", Condition.exists("previousAssignee"));
    assertTrue(
        refused("EntityAssigned", Condition.exact("assigned", "x"))
            .contains("did you mean 'assignee'?"));
  }

  /**
   * qits-2707: ErrorIssueOpened and ErrorIssueRegressed (qits-observability) were uncatalogued, so
   * a wait on a new or regressed error issue was a 400.
   */
  @Test
  void errorIssueOpenedIsChecked() {
    admitted("ErrorIssueOpened", Condition.exact("serviceName", "qits-edge"));
    admitted("ErrorIssueOpened", Condition.exists("fingerprint"), Condition.exists("traceId"));
    assertTrue(
        refused("ErrorIssueOpened", Condition.exact("service", "qits-edge"))
            .contains("did you mean 'serviceName'?"));
    refused("ErrorIssueOpened", Condition.exists("dismissedAt"));
  }

  @Test
  void errorIssueRegressedIsChecked() {
    admitted(
        "ErrorIssueRegressed",
        Condition.exact("serviceName", "qits-edge"),
        Condition.exact("regressions", "2"));
    admitted("ErrorIssueRegressed", Condition.exists("dismissedAt"));
    admitted("ErrorIssueRegressed", Condition.exact("occurrences", "10"));
    assertTrue(
        refused("ErrorIssueRegressed", Condition.exact("regression", "2"))
            .contains("did you mean 'regressions'?"));
  }

  /**
   * qits-3214: fields their publishers carry but nobody transcribed, found against live payloads.
   * {@code projectId?} on TargetLeaseChanged is the wait that was refused.
   */
  @Test
  void theFieldsQits3214FoundMissingAreAdmitted() {
    admitted("TargetLeaseChanged", Condition.exists("projectId"));
    admitted("TargetLeaseChanged", Condition.exact("projectId", "qits"), Condition.exact("targetName", "w"));
    for (String deployment :
        List.of("DeploymentQueued", "DeploymentStarted", "DeploymentActive", "DeploymentFailed")) {
      admitted(deployment, Condition.exact("projectId", "qits"));
    }
    admitted("EntityCommented", Condition.exact("authorName", "developer"));
    admitted("EntityCommented", Condition.exact("rootEntityId", "e"));
    admitted("SoftwareRelease", Condition.exact("releaseRequestQualifiedId", "qits-qits-rr-1"));
    admitted("SoftwareRelease", Condition.exact("deployHold", "true"));
    admitted("SCMRelease", Condition.exact("deployHold", "true"));
  }

  /**
   * qits-3226: the six events in the stream that had no entry, so a wait naming one was refused as
   * an event the platform does not publish.
   */
  @Test
  void theEventsQits3226FoundUncataloguedAreAdmitted() {
    admitted("EntityCreated", Condition.exact("qualifiedId", "qits-1"), Condition.exact("projectId", "qits"));
    admitted("EntityCreated", Condition.exact("rootEntityId", "e"), Condition.exact("changedByName", "developer"));
    admitted("ProcessRunChanged", Condition.exact("runId", "r"), Condition.exact("status", "SUCCEEDED"));
    admitted("ProcessRunChanged", Condition.exact("dryRun", "true"), Condition.exists("finishedAt"));
    admitted("ProcessRunStepChanged", Condition.exact("stepId", "build"), Condition.exact("kind", "k"));
    admitted("TargetDeleted", Condition.exact("targetName", "w"));
    admitted("TargetDeleted", Condition.exact("targetId", "t"));
    admitted("ApplicationRollbackRequested", Condition.exact("applicationName", "qits-ci"), Condition.exists("projectId"));
    admitted("EntityBlockChanged", Condition.exact("blocked", "true"), Condition.exact("neededBy[]", "x"));
    assertTrue(
        refused("EntityBlockChanged", Condition.exact("neededBy", "x")).contains("is a list"),
        "neededBy is a list of ids");
    assertTrue(
        refused("TargetDeleted", Condition.exists("occurredAt")).contains("rides the envelope"),
        "occurredAt is the envelope's, not a payload field");
  }
}
