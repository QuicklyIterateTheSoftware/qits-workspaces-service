package eu.wohlben.qits.workspaces.wiring;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * qits-toggles' toggle read ({@code getToggleBoolean}), the call {@link HttpGitHostToggles} makes
 * for each githost toggle (qits-3142). The answer is the JSON {@code true} or {@code false}, read as
 * text. {@link HttpGitHostToggles} builds it against {@code qits.toggles.url} (scheme, host and
 * port, no path; qits-toggles serves its own {@code /toggles/api} segment). Remove with qits-3168.
 */
@Path("/toggles/api/toggle")
@RegisterRestClient(configKey = "qits-toggles")
public interface TogglesBooleans {

  @GET
  @Path("/{slug}/boolean")
  @Produces(MediaType.APPLICATION_JSON)
  String get(
      @HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
      @PathParam("slug") String slug);
}
