package eu.wohlben.qits.workspaces.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.workspaces.control.WorkItemBlocker;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.junit.QuarkusTest;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpWorkItemBlocker} (qits-3007) against a real HTTP server and a real REST client, for
 * {@link HttpAgentWaitingReporterTest}'s reason: which refusals fall back to a comment depends on
 * the exception types the generated client actually throws.
 */
@QuarkusTest
public class HttpWorkItemBlockerTest {

  private HttpServer server;

  private final List<String> paths = new CopyOnWriteArrayList<>();
  private final List<String> bearers = new CopyOnWriteArrayList<>();
  private final List<String> bodies = new CopyOnWriteArrayList<>();

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  /** A stub answering the block with {@code blockStatus} and the comment with 200. */
  private String serve(int blockStatus) throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          paths.add(exchange.getRequestMethod() + " " + path);
          bearers.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
          bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] answer =
              path.endsWith("/blocked") && blockStatus == 200
                  ? "{\"block\":{\"blocked\":true,\"blockSource\":\"EXPLICIT\"}}"
                      .getBytes(StandardCharsets.UTF_8)
                  : path.endsWith("/comments")
                      ? "{\"comment\":{\"id\":\"c-1\"}}".getBytes(StandardCharsets.UTF_8)
                      : new byte[0];
          int status = path.endsWith("/blocked") ? blockStatus : 200;
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, answer.length == 0 ? -1 : answer.length);
          if (answer.length > 0) {
            exchange.getResponseBody().write(answer);
          }
          exchange.close();
        });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static HttpWorkItemBlocker blockerAgainst(String baseUrl) {
    HttpWorkItemBlocker blocker = new HttpWorkItemBlocker();
    blocker.projectsBearer =
        new IdpProjectsBearer() {
          @Override
          public Optional<String> authorization() {
            return Optional.of("Bearer machine");
          }
        };
    blocker.door =
        QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI.create(baseUrl))
            .build(ProjectsWorkBlocks.class);
    return blocker;
  }

  @Test
  public void theItemIsBlockedWithTheReasonAndTheServiceBearer() throws Exception {
    String base = serve(200);

    assertEquals(
        WorkItemBlocker.Outcome.BLOCKED, blockerAgainst(base).block("qits-1", "it never came up"));

    assertEquals(List.of("POST /projects/api/work/qits-1/blocked"), paths);
    assertEquals(List.of("Bearer machine"), bearers);
    assertTrue(bodies.get(0).contains("\"blocked\":true"), bodies.get(0));
    assertTrue(bodies.get(0).contains("\"reason\":\"it never came up\""), bodies.get(0));
  }

  @Test
  public void aRefusedBlockIsSaidAsAComment() throws Exception {
    for (int refused : new int[] {403, 404, 405, 409}) {
      paths.clear();
      bodies.clear();
      String base = serve(refused);

      assertEquals(
          WorkItemBlocker.Outcome.COMMENTED,
          blockerAgainst(base).block("qits-1", "it never came up"),
          "answered " + refused);

      assertEquals(
          List.of(
              "POST /projects/api/work/qits-1/blocked", "POST /projects/api/work/qits-1/comments"),
          paths);
      assertTrue(bodies.get(1).contains("Blocked: it never came up"), bodies.get(1));
      server.stop(0);
    }
  }

  @Test
  public void anyOtherAnswerThrows() throws Exception {
    String base = serve(500);

    assertThrows(
        IllegalStateException.class, () -> blockerAgainst(base).block("qits-1", "it never came up"));
    assertEquals(List.of("POST /projects/api/work/qits-1/blocked"), paths);
  }
}
