package eu.wohlben.qits.workspaces.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.eventstream.selection.EventSelection;
import eu.wohlben.qits.eventstream.selection.EventSelection.Condition;
import eu.wohlben.qits.eventstream.selection.EventSelection.Op;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>The wait door's check, with the live stream as the second witness</b> (qits-3226).
 *
 * <p>{@link EventPayloadCatalog} answers first, and for qits-workspaces' own events it is pinned to
 * the records ({@code EventPayloadCatalogDriftTest}). Every other publisher's entry is transcribed by
 * hand, and no publisher ships an event schema this build could pin it against, so a field a
 * publisher adds was refused at the door until somebody transcribed it (qits-3214 found ten). So
 * when the catalogue refuses a condition — a field it does not list, or an event it does not name —
 * this reads the recent events of that name back through {@link RecentEvents} (the look-back's own
 * port, qits-1668), over widening windows of {@link #WINDOWS} capped at {@code
 * qits.workspaces.waits.field-witness-window}, and admits the condition when some payload resolves
 * its path the way {@code EventSelectionEvaluator} walks it: each segment an object key carrying a
 * non-null value, a {@code name[]} segment a list with some element that resolves the rest, and an
 * {@code exact}/{@code prefix} ending on a single value. An uncatalogued event also needs at least
 * one event of its name to have been published.
 *
 * <p>An admission on live evidence is logged as a WARN naming the event, the path and the witnessing
 * event: that line is the drift signal, saying which entry {@code event-fields.json} lacks. A
 * condition no recent payload carries keeps the catalogue's refusal and its did-you-mean hint, and a
 * log that cannot be read (or a window of zero) leaves every refusal as the catalogue gave it. The
 * hand list therefore stays what it is best at — refusing a typo at once with a good hint — while a
 * publisher's new field is waitable from the first event that carries it.
 */
@ApplicationScoped
public class LiveEventFields {

  private static final Logger LOG = Logger.getLogger(LiveEventFields.class);

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The windows read back in turn, each capped at the configured one; the first witness ends it. */
  static final List<Duration> WINDOWS = List.of(Duration.ofHours(1), Duration.ofDays(1), Duration.ofDays(7));

  /** The event log; absent means the catalogue's answer is final. */
  @Inject Instance<RecentEvents> recentEvents;

  /** How far back a refused condition looks for a witness; zero turns the witness off. */
  @ConfigProperty(name = "qits.workspaces.waits.field-witness-window", defaultValue = "P7D")
  Duration window;

  /** Why the selection can never match, in one sentence for a 400; empty when it can. */
  public Optional<String> refusal(EventSelection selection) {
    RecentEvents log =
        window.isZero() || window.isNegative() || !recentEvents.isResolvable() ? null : recentEvents.get();
    return refusal(EventPayloadCatalog.shipped(), log, window, selection, Instant.now());
  }

  /**
   * The check itself: the catalogue's refusal unless {@code log} witnesses every condition it
   * refuses; a null {@code log} is the catalogue alone.
   */
  static Optional<String> refusal(
      EventPayloadCatalog catalog, RecentEvents log, Duration cap, EventSelection selection, Instant now) {
    Optional<String> refused = catalog.refusal(selection);
    if (refused.isEmpty() || log == null) {
      return refused;
    }
    String event = selection.event();
    boolean uncatalogued = catalog.payload(event).isEmpty();
    // The conditions the catalogue refuses, each with its own refusal, in the selection's order.
    Map<Condition, String> open = new LinkedHashMap<>();
    for (List<Condition> group : selection.when()) {
      for (Condition condition : group) {
        catalog.refusal(event, condition).ifPresent(reason -> open.putIfAbsent(condition, reason));
      }
    }
    Map<Condition, String> witnesses = new LinkedHashMap<>();
    boolean published = !uncatalogued;
    String publishedBy = null;
    for (Duration window : windows(cap)) {
      List<EventFrame> frames;
      try {
        frames = log.since(event, now.minus(window));
      } catch (RuntimeException unreadable) {
        LOG.debugf("Wait check: could not read recent %s events, so the catalogue's answer stands: %s", event, unreadable.getMessage());
        return refused;
      }
      for (EventFrame frame : frames) {
        JsonNode payload = payload(frame);
        if (payload == null) {
          continue;
        }
        if (!published) {
          published = true;
          publishedBy = frame.id();
        }
        for (Condition condition : List.copyOf(open.keySet())) {
          if (resolves(payload, condition.path().split("\\.", -1), 0, condition.op())) {
            open.remove(condition);
            witnesses.put(condition, frame.id());
          }
        }
      }
      if (published && open.isEmpty()) {
        if (uncatalogued) {
          LOG.warnf(
              "Wait check: %s is not in %s but was published (event %s); admitted on live evidence,"
                  + " so the catalogue lacks its entry.",
              event, EventPayloadCatalog.RESOURCE, publishedBy);
        }
        witnesses.forEach(
            (condition, eventId) ->
                LOG.warnf(
                    "Wait check: %s's '%s' is not in %s but event %s carries it; admitted on live"
                        + " evidence, so the catalogue lacks the field.",
                    event, condition.path(), EventPayloadCatalog.RESOURCE, eventId));
        return Optional.empty();
      }
    }
    // The first condition still without a witness answers; an uncatalogued event's refusal is the
    // event's own either way.
    return uncatalogued || open.isEmpty() ? refused : Optional.of(open.values().iterator().next());
  }

  /** {@link #WINDOWS} capped at {@code cap}, ending with the cap itself. */
  static List<Duration> windows(Duration cap) {
    List<Duration> out = new ArrayList<>();
    for (Duration window : WINDOWS) {
      if (window.compareTo(cap) < 0) {
        out.add(window);
      }
    }
    out.add(cap);
    return out;
  }

  private static JsonNode payload(EventFrame frame) {
    if (frame.payload() == null) {
      return null;
    }
    try {
      JsonNode node = JSON.readTree(frame.payload());
      return node != null && node.isObject() ? node : null;
    } catch (IOException unreadable) {
      return null;
    }
  }

  /** Whether {@code node} carries the path from {@code segments[at]} on, as the evaluator walks it. */
  static boolean resolves(JsonNode node, String[] segments, int at, Op op) {
    if (at == segments.length) {
      return (op != Op.EXACT && op != Op.PREFIX) || node.isValueNode();
    }
    String segment = segments[at];
    boolean each = segment.endsWith("[]");
    String name = each ? segment.substring(0, segment.length() - 2) : segment;
    if (!node.isObject()) {
      return false;
    }
    JsonNode child = node.get(name);
    if (child == null || child.isNull()) {
      return false;
    }
    if (!each) {
      return resolves(child, segments, at + 1, op);
    }
    if (!child.isArray()) {
      return false;
    }
    for (JsonNode element : child) {
      if (resolves(element, segments, at + 1, op)) {
        return true;
      }
    }
    return false;
  }
}
