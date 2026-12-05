package eu.wohlben.qits.workspaces.wiring;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * qits-projects' project list ({@code listProjects}, {@code GET /projects/api/projects}), read for
 * one fact: which slug each project id has (epic qits-2909, qits-2953). {@link ProjectSlugs} is the
 * one reader; it keeps the answer and decides when to ask again. Only {@code id} and {@code slug}
 * are bound; anything else qits-projects returns is ignored.
 */
@Path("/projects/api/projects")
@RegisterRestClient(configKey = "qits-projects")
@RegisterForReflection(
    targets = {
      ProjectsProjects.ListResponse.class,
      ProjectsProjects.Entry.class,
      ProjectsProjects.Project.class
    })
public interface ProjectsProjects {

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  ListResponse list(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization);

  @JsonIgnoreProperties(ignoreUnknown = true)
  record ListResponse(List<Entry> entries) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  record Entry(Project project) {}

  /** One project, narrowed to its id and its logical id. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record Project(String id, String slug) {}
}
