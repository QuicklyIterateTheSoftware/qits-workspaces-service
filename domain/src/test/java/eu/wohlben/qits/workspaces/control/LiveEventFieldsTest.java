package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.selection.EventSelection;
import eu.wohlben.qits.eventstream.selection.EventSelection.Condition;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link LiveEventFields} (qits-3226): a condition the hand-kept catalogue refuses is admitted when a
 * recently published payload of its event carries the path, and refused as the catalogue says when
 * none does or the log cannot be read.
 */
class LiveEventFieldsTest {

  private static final EventPayloadCatalog CATALOG = EventPayloadCatalog.shipped();

  private static final Instant NOW = Instant.parse("2026-12-05T20:00:00Z");

  private static final Duration CAP = Duration.ofDays(7);

  private final FakeRecentEvents log = new FakeRecentEvents();

  private Optional<String> check(String event, Condition... group) {
    EventSelection selection = group.length == 0 ? EventSelection.of(event) : EventSelection.of(event, group);
    return LiveEventFields.refusal(CATALOG, log, CAP, selection, NOW);
  }

  private void published(String id, String event, Duration ago, String payload) {
    log.add(id, event, NOW.minus(ago), payload);
  }

  @Test
  void aFieldTheCatalogueLacksIsAdmittedOnARecentPayloadCarryingIt() {
    published("e1", "BuildStatusChanged", Duration.ofMinutes(5), "{\"repoName\":\"r\",\"freshField\":\"x\"}");
    assertEquals(Optional.empty(), check("BuildStatusChanged", Condition.exact("freshField", "x")));
    assertEquals(
        Optional.empty(),
        check("BuildStatusChanged", Condition.exact("repoName", "r"), Condition.exists("freshField")),
        "a catalogued condition beside it needs no witness");
  }

  @Test
  void theWindowsWidenUntilAWitnessIsFound() {
    published("old", "BuildStatusChanged", Duration.ofDays(3), "{\"freshField\":\"x\"}");
    assertEquals(Optional.empty(), check("BuildStatusChanged", Condition.exists("freshField")));
    assertEquals(
        List.of(NOW.minus(Duration.ofHours(1)), NOW.minus(Duration.ofDays(1)), NOW.minus(CAP)), log.asked());
  }

  @Test
  void aPayloadOlderThanTheWindowWitnessesNothing() {
    published("ancient", "BuildStatusChanged", Duration.ofDays(8), "{\"freshField\":\"x\"}");
    assertTrue(check("BuildStatusChanged", Condition.exists("freshField")).isPresent());
  }

  @Test
  void anUnwitnessedPathKeepsTheCataloguesRefusal() {
    published("e1", "BuildStatusChanged", Duration.ofMinutes(5), "{\"repoName\":\"r\"}");
    EventSelection selection = EventSelection.of("BuildStatusChanged", Condition.exact("repositoryName", "r"));
    assertEquals(CATALOG.refusal(selection), LiveEventFields.refusal(CATALOG, log, CAP, selection, NOW));
  }

  @Test
  void theRefusalNamesTheConditionStillWithoutAWitness() {
    published("e1", "BuildStatusChanged", Duration.ofMinutes(5), "{\"freshField\":\"x\"}");
    String reason =
        check("BuildStatusChanged", Condition.exists("freshField"), Condition.exact("stauts", "1")).orElseThrow();
    assertTrue(reason.contains("'stauts'") && reason.contains("did you mean 'status'?"), reason);
  }

  @Test
  void anUncataloguedEventIsAdmittedWhenPublishedWithEverySelectedPath() {
    published("n1", "BrandNewEvent", Duration.ofMinutes(5), "{\"items\":[{\"name\":\"a\"}],\"kind\":\"k\"}");
    assertEquals(Optional.empty(), check("BrandNewEvent"));
    assertEquals(Optional.empty(), check("BrandNewEvent", Condition.exact("items[].name", "a"), Condition.exact("kind", "k")));
    assertTrue(check("BrandNewEvent", Condition.exact("other", "a")).orElseThrow().contains("not an event the platform publishes"));
  }

  @Test
  void anUnpublishedUncataloguedEventIsRefusedAsBefore() {
    EventSelection selection = EventSelection.of("BuildStatusChangd");
    Optional<String> reason = LiveEventFields.refusal(CATALOG, log, CAP, selection, NOW);
    assertEquals(CATALOG.refusal(selection), reason);
    assertTrue(reason.orElseThrow().contains("did you mean 'BuildStatusChanged'?"), reason.get());
  }

  @Test
  void thePathIsWalkedAsTheMatcherWalksIt() {
    published(
        "n1",
        "BrandNewEvent",
        Duration.ofMinutes(5),
        "{\"items\":[{\"name\":\"a\"}],\"tags\":[\"t\"],\"meta\":{\"by\":\"x\"},\"gone\":null}");
    assertEquals(Optional.empty(), check("BrandNewEvent", Condition.exact("meta.by", "x")));
    assertEquals(Optional.empty(), check("BrandNewEvent", Condition.exact("tags[]", "t")));
    assertEquals(Optional.empty(), check("BrandNewEvent", Condition.exists("items")), "exists holds on a list");
    assertTrue(check("BrandNewEvent", Condition.exact("items", "a")).isPresent(), "exact never matches a list");
    assertTrue(check("BrandNewEvent", Condition.exact("meta", "a")).isPresent(), "nor an object");
    assertTrue(check("BrandNewEvent", Condition.exact("items.name", "a")).isPresent(), "a list needs []");
    assertTrue(check("BrandNewEvent", Condition.exact("meta[].by", "a")).isPresent(), "[] needs a list");
    assertTrue(check("BrandNewEvent", Condition.exists("gone")).isPresent(), "a null is no field");
  }

  @Test
  void anUnreadableLogLeavesTheCataloguesRefusal() {
    log.failWith(new IllegalStateException("qits-events is down"));
    EventSelection selection = EventSelection.of("BuildStatusChanged", Condition.exists("freshField"));
    assertEquals(CATALOG.refusal(selection), LiveEventFields.refusal(CATALOG, log, CAP, selection, NOW));
  }

  @Test
  void noLogIsTheCatalogueAlone() {
    EventSelection selection = EventSelection.of("BuildStatusChanged", Condition.exists("freshField"));
    assertEquals(CATALOG.refusal(selection), LiveEventFields.refusal(CATALOG, null, CAP, selection, NOW));
    assertEquals(
        Optional.empty(),
        LiveEventFields.refusal(
            CATALOG, null, CAP, EventSelection.of("BuildStatusChanged", Condition.exact("repoName", "r")), NOW));
  }

  @Test
  void anAdmittedSelectionNeverReadsTheLog() {
    assertEquals(Optional.empty(), check("BuildStatusChanged", Condition.exact("repoName", "r")));
    assertEquals(List.of(), log.asked());
  }

  @Test
  void theWindowsAreCappedAtTheConfiguredOne() {
    assertEquals(List.of(Duration.ofHours(1), Duration.ofDays(1), Duration.ofDays(7)), LiveEventFields.windows(CAP));
    assertEquals(List.of(Duration.ofHours(1), Duration.ofHours(6)), LiveEventFields.windows(Duration.ofHours(6)));
    assertEquals(
        List.of(Duration.ofHours(1), Duration.ofDays(1), Duration.ofDays(7), Duration.ofDays(30)),
        LiveEventFields.windows(Duration.ofDays(30)));
  }
}
