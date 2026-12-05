package eu.wohlben.qits.workspaces.wiring;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

/**
 * The project an event names, by its logical id (epic qits-2909, qits-2953): the project's SLUG.
 *
 * <p>This service holds a project as the id its repository registry and its callers' tokens name it
 * by, which is the project's UUID. The events translate it on the way out ({@code EventTwins}); the
 * rows, the API and the wait doors keep what they hold.
 *
 * <ul>
 *   <li>A value that is not UUID-shaped is already a logical id and goes out unchanged.
 *   <li>A UUID becomes its slug through qits-projects' {@code listProjects} ({@link
 *       ProjectsProjects}), read once and kept, with this service's {@code qits} bearer. A UUID the
 *       kept list does not know, or a list older than {@link #MAX_AGE}, causes one re-read, at most
 *       every {@link #REFRESH_FLOOR}, failed reads included.
 *   <li>A UUID no list can name goes out as the UUID. Every consumer of these events reads either
 *       form (qits-3077, qits-3078, qits-3083, qits-3095, qits-3160), so an event that names its
 *       project by id is still understood, where one with no project would lose it.
 * </ul>
 *
 * <p><b>It never throws.</b> It runs on the publishing thread, and an unreachable qits-projects
 * costs at most one bounded read a minute. No bearer (the client is off, as in {@code %test}) means
 * no read, and the id goes out unchanged.
 */
@ApplicationScoped
public class ProjectSlugs {

  private static final Logger LOG = Logger.getLogger(ProjectSlugs.class);

  /** The least time between two list reads. */
  static final Duration REFRESH_FLOOR = Duration.ofMinutes(1);

  /** How long a successful read stands before the next lookup re-reads it (a renamed slug). */
  static final Duration MAX_AGE = Duration.ofMinutes(15);

  private static final Pattern UUID_SHAPED =
      Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  @Inject @RestClient ProjectsProjects projects;

  @Inject IdpProjectsBearer projectsBearer;

  /** The {@code qits} bearer; empty when the client is off (as in {@code %test}). */
  Supplier<Optional<String>> bearer = () -> projectsBearer.authorization();

  Clock clock = Clock.systemUTC();

  /** Project id (lower case) to slug; null until the first successful read. */
  private volatile Map<String, String> slugs;

  private Instant readAt = Instant.EPOCH;

  private Instant triedAt;

  /** The lookup over a given client, bearer and clock, outside CDI: the pact and the unit tests. */
  public static ProjectSlugs over(
      ProjectsProjects projects, Supplier<Optional<String>> bearer, Clock clock) {
    ProjectSlugs slugs = new ProjectSlugs();
    slugs.projects = projects;
    slugs.bearer = bearer;
    slugs.clock = clock;
    return slugs;
  }

  /**
   * The project's logical id: {@code projectId} itself when it is null, blank or not a UUID, its
   * slug when the project list names one, and the UUID unchanged when none can be had.
   */
  public String logicalId(String projectId) {
    if (projectId == null || projectId.isBlank() || !UUID_SHAPED.matcher(projectId).matches()) {
      return projectId;
    }
    String key = projectId.toLowerCase(Locale.ROOT);
    Map<String, String> known = slugs;
    if (known != null && known.containsKey(key) && !stale()) {
      return known.get(key);
    }
    known = refresh(known);
    String slug = known == null ? null : known.get(key);
    return slug == null ? projectId : slug;
  }

  private boolean stale() {
    return clock.instant().isAfter(readAt.plus(MAX_AGE));
  }

  private synchronized Map<String, String> refresh(Map<String, String> seen) {
    if (slugs != seen) {
      return slugs;
    }
    Instant now = clock.instant();
    if (triedAt != null && now.isBefore(triedAt.plus(REFRESH_FLOOR))) {
      return slugs;
    }
    triedAt = now;
    try {
      Optional<String> authorization = bearer.get();
      if (authorization.isEmpty()) {
        LOG.debug("no qits bearer (the client is off): events keep naming projects by id");
        return slugs;
      }
      ProjectsProjects.ListResponse answer = projects.list(authorization.get());
      Map<String, String> read = new HashMap<>();
      if (answer != null && answer.entries() != null) {
        for (ProjectsProjects.Entry entry : answer.entries()) {
          ProjectsProjects.Project project = entry == null ? null : entry.project();
          if (project != null
              && project.id() != null
              && project.slug() != null
              && !project.slug().isBlank()) {
            read.put(project.id().toLowerCase(Locale.ROOT), project.slug());
          }
        }
      }
      slugs = Map.copyOf(read);
      readAt = now;
    } catch (RuntimeException failed) {
      LOG.warnf(
          "qits-projects' project list could not be read; events keep naming unknown projects by"
              + " id: %s",
          failed.getMessage());
    }
    return slugs;
  }
}
