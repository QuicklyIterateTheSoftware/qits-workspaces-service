package eu.wohlben.qits.workspaces.wiring;

import eu.wohlben.qits.workspaces.wiring.IdpUserSubjects.SubjectView;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

/**
 * Subject to username, the epic qits-2909 resolver (qits-2953, as qits-2958 built it in
 * qits-network-access): one small copy in each publisher rather than a shared library, so each
 * keeps its own pact against qits-idp. It names {@code AgentStopped}'s {@code by} as {@code
 * byName}.
 *
 * <ul>
 *   <li><b>A person</b> (a UUID subject, their account id) is looked up in qits-idp's {@code
 *       listUserSubjects} with this service's own {@code qits:system} bearer. The whole list is
 *       kept for {@link #FRESH}: a rename shows within minutes, and an event costs no call while
 *       the list is fresh.
 *   <li><b>An agent or a service client</b> ({@code tok-…}) is already a readable client id and is
 *       answered unchanged; qits-idp has no account for it.
 *   <li><b>On failure</b> (qits-idp unreachable or refusing, no bearer) the last list read is used
 *       if there is one, else the name is empty and the event goes out without it. qits-idp is
 *       asked at most once per {@link #RETRY_AFTER} on a miss, so an unknown subject or an outage
 *       does not turn every event into a call.
 * </ul>
 */
@ApplicationScoped
public class IdpUserNames {

  static final Duration FRESH = Duration.ofMinutes(10);

  static final Duration RETRY_AFTER = Duration.ofSeconds(30);

  private static final Logger LOG = Logger.getLogger(IdpUserNames.class);

  @Inject @RestClient IdpUserSubjects idp;

  @Inject IdpProjectsBearer projectsBearer;

  /** The {@code qits} bearer; empty when the client is off (as in {@code %test}). */
  Supplier<Optional<String>> bearer = () -> projectsBearer.authorization();

  Clock clock = Clock.systemUTC();

  private volatile Map<String, String> names = Map.of();

  private volatile Instant readAt;

  private Instant askedAt;

  /** The lookup over a given client, bearer and clock, outside CDI: the pact and the unit tests. */
  public static IdpUserNames over(
      IdpUserSubjects idp, Supplier<Optional<String>> bearer, Clock clock) {
    IdpUserNames names = new IdpUserNames();
    names.idp = idp;
    names.bearer = bearer;
    names.clock = clock;
    return names;
  }

  /** {@code subject}'s readable name, or empty when it is unknown or could not be asked. */
  public Optional<String> of(String subject) {
    if (subject == null || subject.isBlank()) {
      return Optional.empty();
    }
    if (!isUuid(subject)) {
      return Optional.of(subject);
    }
    String known = names.get(subject);
    if (known == null || !fresh()) {
      refresh();
      known = names.get(subject);
    }
    return Optional.ofNullable(known);
  }

  private boolean fresh() {
    Instant at = readAt;
    return at != null && clock.instant().isBefore(at.plus(FRESH));
  }

  private synchronized void refresh() {
    Instant now = clock.instant();
    if (askedAt != null && now.isBefore(askedAt.plus(RETRY_AFTER))) {
      return;
    }
    askedAt = now;
    try {
      Optional<String> authorization = bearer.get();
      if (authorization.isEmpty()) {
        LOG.debug("no qits bearer (the client is off): people's names are left out of events");
        return;
      }
      List<SubjectView> answer = idp.listUserSubjects(authorization.get());
      Map<String, String> read = new HashMap<>();
      for (SubjectView view : answer == null ? List.<SubjectView>of() : answer) {
        if (view != null && view.subject() != null && view.username() != null) {
          read.put(view.subject(), view.username());
        }
      }
      names = Map.copyOf(read);
      readAt = now;
    } catch (RuntimeException failed) {
      LOG.warnf(
          "qits-idp's user subjects could not be read; people's names are left out of events: %s",
          failed.getMessage());
    }
  }

  private static boolean isUuid(String subject) {
    try {
      UUID.fromString(subject);
      return subject.length() == 36;
    } catch (IllegalArgumentException notOne) {
      return false;
    }
  }
}
