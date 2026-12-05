package eu.wohlben.qits.workspaces.bus;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.workspaces.control.RepositoryLookup;
import eu.wohlben.qits.workspaces.control.WorkItemLookup;
import eu.wohlben.qits.workspaces.wiring.IdpUserNames;
import eu.wohlben.qits.workspaces.wiring.ProjectSlugs;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * <b>The readable twins of an event's ids</b> (epic qits-2909, qits-2953): {@code repoName} beside
 * {@code repositoryId}, the repository's name in qits-projects, and {@code workQualifiedId} beside
 * {@code workId}, the work item's qualified id ({@code qits-2909}). The ids stay the machine
 * identity no screen shows; screens and filters use the twins (owner, qits-2983).
 *
 * <p><b>Filled in one place, on the publishing thread</b>, rather than at each of the two dozen
 * places that build an event: every event record whose components include a twin left null gets it
 * here, through the record's canonical constructor, before the bus sees the event. A record that
 * has no twin component, or whose twin is already set, passes through untouched.
 *
 * <p><b>Looked up, not stored</b>, so a rename is right from the next lookup on: the repository
 * through {@link RepositoryLookup}, the work item through {@link WorkItemLookup}, each answer kept
 * for {@link #TTL}. A lookup that fails or finds nothing leaves the twin out, and the event is
 * published anyway; an unknown answer is not kept, so the next event asks again.
 *
 * <p><b>{@code byName} beside {@code by}</b> (the caller's principal, {@code AgentStopped}): a
 * person's UUID subject is named by their qits-idp username, an agent's or service client's {@code
 * tok-…} id passes through unchanged. {@link IdpUserNames} keeps its own list and pace; a lookup
 * that fails leaves the name out, and the event is published anyway.
 *
 * <p><b>{@code projectId} is the project's slug</b> (phase B of epic qits-2909): the project's one
 * field that is replaced rather than twinned, as the owner ruled. A UUID {@code projectId} becomes
 * the slug {@link ProjectSlugs} names; a value that is not a UUID, or a project no list can name,
 * goes out unchanged, and every consumer reads either form.
 */
@ApplicationScoped
public class EventTwins {

  private static final Logger LOG = Logger.getLogger(EventTwins.class);

  /** How long a looked-up name is kept: short enough that a rename shows within minutes. */
  static final Duration TTL = Duration.ofMinutes(10);

  @Inject RepositoryLookup repositories;

  @Inject WorkItemLookup workItems;

  @Inject IdpUserNames userNames;

  @Inject ProjectSlugs projectSlugs;

  Clock clock = Clock.systemUTC();

  private record Held(String value, Instant until) {}

  private final Map<String, Held> repoNames = new ConcurrentHashMap<>();
  private final Map<String, Held> workQualifiedIds = new ConcurrentHashMap<>();

  /** {@code event} with its missing twins filled, or {@code event} itself when it needs none. */
  public QitsEvent fill(QitsEvent event) {
    Class<?> type = event.getClass();
    if (!type.isRecord()) {
      return event;
    }
    RecordComponent[] components = type.getRecordComponents();
    Object[] values = new Object[components.length];
    Class<?>[] types = new Class<?>[components.length];
    int repoName = -1;
    int workQualifiedId = -1;
    int byName = -1;
    int projectId = -1;
    String repositoryId = null;
    String workId = null;
    String by = null;
    try {
      for (int i = 0; i < components.length; i++) {
        RecordComponent component = components[i];
        types[i] = component.getType();
        values[i] = component.getAccessor().invoke(event);
        switch (component.getName()) {
          case "repoName" -> repoName = i;
          case "workQualifiedId" -> workQualifiedId = i;
          case "byName" -> byName = i;
          case "projectId" -> projectId = types[i] == String.class ? i : -1;
          case "by" -> by = values[i] instanceof String s ? s : null;
          case "repositoryId" -> repositoryId = values[i] instanceof String s ? s : null;
          case "workId" -> workId = values[i] instanceof String s ? s : null;
          default -> {}
        }
      }
      boolean changed = false;
      if (repoName >= 0 && values[repoName] == null && repositoryId != null) {
        String name = held(repoNames, repositoryId, this::repositoryName);
        if (name != null) {
          values[repoName] = name;
          changed = true;
        }
      }
      if (workQualifiedId >= 0 && values[workQualifiedId] == null && workId != null) {
        String qualified = held(workQualifiedIds, workId, this::qualifiedId);
        if (qualified != null) {
          values[workQualifiedId] = qualified;
          changed = true;
        }
      }
      if (byName >= 0 && values[byName] == null && by != null) {
        String name = userName(by);
        if (name != null) {
          values[byName] = name;
          changed = true;
        }
      }
      if (projectId >= 0 && values[projectId] instanceof String id) {
        String slug = projectSlug(id);
        if (slug != null && !slug.equals(id)) {
          values[projectId] = slug;
          changed = true;
        }
      }
      if (!changed) {
        return event;
      }
      Constructor<?> canonical = type.getDeclaredConstructor(types);
      return (QitsEvent) canonical.newInstance(values);
    } catch (VirtualMachineError fatal) {
      throw fatal;
    } catch (Throwable e) {
      // A reflection failure — including a native image's missing-registration error, which is an
      // Error rather than an exception — costs the twins, never the event.
      LOG.debugf("no readable twins for %s: %s", event.signature(), e.toString());
      return event;
    }
  }

  private String held(Map<String, Held> cache, String id, Function<String, Optional<String>> lookup) {
    Instant now = clock.instant();
    Held held = cache.get(id);
    if (held != null && now.isBefore(held.until())) {
      return held.value();
    }
    Optional<String> found;
    try {
      found = lookup.apply(id);
    } catch (RuntimeException unreachable) {
      LOG.debugf("twin lookup for %s failed: %s", id, unreachable.toString());
      return held == null ? null : held.value();
    }
    if (found.isEmpty()) {
      cache.remove(id);
      return null;
    }
    cache.put(id, new Held(found.get(), now.plus(TTL)));
    return found.get();
  }

  private String userName(String subject) {
    try {
      return userNames.of(subject).orElse(null);
    } catch (RuntimeException unreachable) {
      LOG.debugf("no name for %s: %s", subject, unreachable.toString());
      return null;
    }
  }

  private String projectSlug(String projectId) {
    try {
      return projectSlugs.logicalId(projectId);
    } catch (RuntimeException unreachable) {
      LOG.debugf("no slug for %s: %s", projectId, unreachable.toString());
      return null;
    }
  }

  private Optional<String> repositoryName(String repositoryId) {
    return repositories.find(repositoryId).map(RepositoryLookup.RepositoryView::name);
  }

  private Optional<String> qualifiedId(String workId) {
    return workItems.find(workId).map(WorkItemLookup.WorkItem::qualifiedId);
  }
}
