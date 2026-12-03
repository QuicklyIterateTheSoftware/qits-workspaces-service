package eu.wohlben.qits.workspaces.wiring;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/**
 * qits-projects' block and thread doors, for the one thing the scheduler says on a work item
 * (qits-3007): an agent whose workspaces keep failing to provision is stopped, and its item is
 * blocked with the reason — or, from a qits-projects that does not let {@code qits:system} block,
 * commented on with it. {@link HttpWorkItemBlocker} is the one caller.
 */
@Path("/projects/api/work")
@RegisterRestClient(configKey = "qits-projects")
@RegisterForReflection(
    targets = {
      ProjectsWorkBlocks.Block.class,
      ProjectsWorkBlocks.Blocked.class,
      ProjectsWorkBlocks.BlockState.class,
      ProjectsWorkBlocks.Comment.class
    })
public interface ProjectsWorkBlocks {

  /** {@code setWorkBlocked}: the item by its entity id or qualified id. */
  @POST
  @Path("/{ref}/blocked")
  @Consumes(MediaType.APPLICATION_JSON)
  @Produces(MediaType.APPLICATION_JSON)
  Blocked block(
      @HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
      @PathParam("ref") String ref,
      Block body);

  /** {@code addWorkComment}: the fallback where the block is refused. Its answer is read by status. */
  @POST
  @Path("/{ref}/comments")
  @Consumes(MediaType.APPLICATION_JSON)
  void comment(
      @HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
      @PathParam("ref") String ref,
      Comment body);

  /** The block request, as qits-projects reads it. */
  record Block(boolean blocked, String reason) {}

  /** The one field read off the block's answer: whether the item is blocked now. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  record Blocked(BlockState block) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  record BlockState(boolean blocked) {}

  /** The comment request, as qits-projects reads it. */
  record Comment(String body) {}
}
