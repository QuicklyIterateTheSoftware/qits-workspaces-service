package eu.wohlben.qits.workspaces.wiring;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * qits-idp's {@code listUserSubjects}, {@code GET /idp/api/user-subjects} (epic qits-2909,
 * qits-2953): every account's {@code subject} (the {@code sub} of its tokens) and {@code
 * username}, for {@link IdpUserNames}. The caller must hold {@code qits:system} (qits-2999): the
 * bearer is this service's own {@code qits} oidc client's ({@link IdpProjectsBearer}).
 *
 * <p>The {@code qits-idp} configKey's url ends in {@code /idp}, as {@link IdpClients}' does; the
 * pact row is in {@code IdpContract}.
 */
@Path("/api/user-subjects")
@RegisterRestClient(configKey = "qits-idp")
public interface IdpUserSubjects {

  /** Hidden: smallrye-openapi would otherwise list this client's route as one this service serves. */
  @GET
  @Operation(hidden = true)
  @Produces(MediaType.APPLICATION_JSON)
  List<SubjectView> listUserSubjects(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization);

  /** One account, narrowed to what the lookup reads; anything else qits-idp adds is ignored. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record SubjectView(String subject, String username) {}
}
