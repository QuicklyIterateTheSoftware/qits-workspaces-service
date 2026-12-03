package eu.wohlben.qits.workspaces.wiring;

import eu.wohlben.qits.workspaces.control.WorkItemBlocker;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

/**
 * {@link WorkItemBlocker} over {@code POST /projects/api/work/{id}/blocked}, with this service's
 * machine bearer (qits-3007). A qits-projects that does not admit {@code qits:system} at that door
 * answers 403 (one older than the door, 404 or 405), and an item at a status that starts no phase
 * answers 409: the reason is then said as a comment, which that bearer may write, so the item's
 * thread names the cause either way. {@code @DefaultBean}, so a
 * test double wins without ambiguity.
 */
@ApplicationScoped
@DefaultBean
public class HttpWorkItemBlocker implements WorkItemBlocker {

  private static final Logger LOG = Logger.getLogger(HttpWorkItemBlocker.class);

  @Inject @RestClient ProjectsWorkBlocks door;

  @Inject IdpProjectsBearer projectsBearer;

  @Override
  public Outcome block(String workId, String reason) {
    String bearer = projectsBearer.authorization().orElse(null);
    try {
      ProjectsWorkBlocks.Blocked blocked =
          door.block(bearer, workId, new ProjectsWorkBlocks.Block(true, reason));
      if (blocked == null || blocked.block() == null || !blocked.block().blocked()) {
        throw new IllegalStateException(
            "qits-projects answered work item " + workId + "'s block without blocking it");
      }
      return Outcome.BLOCKED;
    } catch (WebApplicationException http) {
      int status = http.getResponse().getStatus();
      if (status != 403 && status != 404 && status != 405 && status != 409) {
        throw new IllegalStateException(
            "qits-projects answered " + status + " to work item " + workId + "'s block", http);
      }
      LOG.infof(
          "qits-projects answered %s to work item %s's block; saying the reason as a comment",
          Integer.valueOf(status), workId);
    }
    comment(workId, reason);
    return Outcome.COMMENTED;
  }

  /** The fallback: the reason on the item's thread, as a block would have put it there. */
  void comment(String workId, String reason) {
    door.comment(
        projectsBearer.authorization().orElse(null),
        workId,
        new ProjectsWorkBlocks.Comment("Blocked: " + reason));
  }
}
