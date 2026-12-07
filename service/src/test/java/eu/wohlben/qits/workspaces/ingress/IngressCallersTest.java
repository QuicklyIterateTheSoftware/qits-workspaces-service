package eu.wohlben.qits.workspaces.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * qits-workspaces' callers through the gate (qits-3260), on 8080 (where the edge and the wire alias
 * land) and on 443 (where they land after the cutover), each in the credential form its code sends:
 *
 * <ul>
 *   <li>Every workspace's qits-workspace-daemon: the control socket ({@code
 *       /workspaces/daemon/{id}}) with a {@code qits:system} JWT or its {@code qits_tok_}; and the
 *       dial-back stream ({@code /workspaces/daemon/stream/{nonce}}), which a DIRECT row's daemon
 *       dials over the wire alias with the nonce alone, and a target-placed one with its bearer.
 *   <li>qits-projects (agent dispatches) and qits-orchestrator (gc branches, pins): their
 *       client-credentials JWT ({@code qits:system}).
 *   <li>The landing app: a person's JWT with CORS, and the container and agent proxies. A capturing
 *       app's page posts to {@code /capture} with a person's JWT.
 *   <li>The {@code qits} CLI and its MCP service: a person's JWT, or a {@code qits_tok_}.
 *   <li>A signed-in browser on swagger-ui ({@code api-docs}), with the {@code qits-session} cookie.
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String API = "/workspaces/api";

  /** A handshake's status: 101, or the refusal's. */
  private int upgrade(boolean ssl, String path, Map<String, String> headers) throws Exception {
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      URL base = ssl ? tls : plain;
      WebSocketConnectOptions options =
          new WebSocketConnectOptions()
              .setHost(base.getHost())
              .setPort(base.getPort())
              .setSsl(ssl)
              .setURI(path)
              .setAllowOriginHeader(headers.containsKey("Origin"));
      // The name the caller dials, as the Host header; the socket goes to the test server.
      options.addHeader("Host", HOST);
      headers.forEach(options::addHeader);
      try {
        WebSocket socket =
            client
                .connect(options)
                .toCompletionStage()
                .toCompletableFuture()
                .get(20, TimeUnit.SECONDS);
        socket.close();
        return 101;
      } catch (ExecutionException e) {
        if (e.getCause() instanceof UpgradeRejectedException rejected) {
          return rejected.getStatus();
        }
        throw e;
      }
    } finally {
      client.close();
    }
  }

  private static void routeAnswered(int status, boolean ssl, String what) {
    assertNotEquals(401, status, port(ssl) + " " + what);
    assertNotEquals(403, status, port(ssl) + " " + what);
  }

  @Test
  void aWorkspaceDaemonReachesItsControlSocket() throws Exception {
    stubIntrospection("qits:agent");
    String socket = "/workspaces/daemon/999999";
    for (boolean ssl : PORTS) {
      routeAnswered(upgrade(ssl, socket, bearer(jwt("qits:system"))), ssl, "system JWT");
      // The daemon's qits_tok_, introspected by the gate. The socket's own check then holds an
      // agent to its own workspace (403 for this unknown one), never the gate (401).
      int token = upgrade(ssl, socket, bearer("qits_tok_daemon-0001"));
      assertTrue(token == 101 || token == 403, port(ssl) + ": " + token);
      assertEquals(401, upgrade(ssl, socket, Map.of()), port(ssl));
    }
  }

  @Test
  void aDirectDaemonsDialBackStaysAnonymous() throws Exception {
    String stream = "/workspaces/daemon/stream/no-such-nonce";
    for (boolean ssl : PORTS) {
      // The nonce alone, as before: an unknown one gets the route's bare 404, not the gate's 401.
      assertEquals(404, upgrade(ssl, stream, Map.of()), port(ssl));
      // A target-placed daemon's bearer is still checked: a junk one is refused by the gate.
      assertEquals(401, upgrade(ssl, stream, bearer("not-a-token")), port(ssl));
      assertEquals(404, upgrade(ssl, stream, bearer(jwt("qits:agent"))), port(ssl));
    }
  }

  @Test
  void thePeerServicesReachTheirRoutes() throws Exception {
    Map<String, String> peer = bearer(jwt("qits:system"));
    for (boolean ssl : PORTS) {
      assertEquals(200, send(ssl, HttpMethod.GET, API + "/pins", peer).status(), port(ssl));
      routeAnswered(
          send(ssl, HttpMethod.GET, API + "/gc/branches", peer).status(), ssl, "gc branches");
      routeAnswered(
          send(ssl, HttpMethod.GET, API + "/agent-dispatches", peer).status(), ssl, "dispatches");
    }
  }

  @Test
  void theProxiesReachTheirRoutes() throws Exception {
    for (boolean ssl : PORTS) {
      for (String proxy : new String[] {"/workspaces/container/999999/", "/workspaces/agent/x/"}) {
        Answer answer = send(ssl, HttpMethod.GET, proxy, bearer(jwt("qits:admin")));
        routeAnswered(answer.status(), ssl, proxy + ": " + answer.text());
        assertEquals(401, send(ssl, HttpMethod.GET, proxy, Map.of()).status(), port(ssl));
      }
    }
  }

  @Test
  void aCapturingPagePostsWithAPersonsJwt() throws Exception {
    byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/capture",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "POST",
                  "Access-Control-Request-Headers", "authorization,content-type"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer post =
          send(
              ssl,
              HttpMethod.POST,
              API + "/capture",
              with(
                  with(bearer(jwt("qits:admin")), "Origin", LANDING),
                  "Content-Type",
                  "application/json"),
              empty);
      routeAnswered(post.status(), ssl, post.text());
    }
  }

  @Test
  void theLandingPageReadsWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/workspaces",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "GET",
                  "Access-Control-Request-Headers", "authorization"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              API + "/pins",
              with(bearer(jwt("qits:admin")), "Origin", LANDING));
      // The list needs a repository the test's fake lookup holds; the route answering is the point.
      routeAnswered(read.status(), ssl, read.text());
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer read = send(ssl, HttpMethod.GET, API + "/workspaces", bearer("qits_tok_agent-0001"));
      routeAnswered(read.status(), ssl, read.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/workspaces/q/openapi", cookie).status());
      assertEquals(200, send(ssl, HttpMethod.GET, "/workspaces/q/swagger-ui/", cookie).status());
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/workspaces", cookie).status(), port(ssl));
    }
  }

  @Test
  void onlyHealthAndTheStreamAreAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200,
          send(ssl, HttpMethod.GET, "/workspaces/q/health/ready", Map.of()).status(),
          port(ssl));
      assertEquals(
          401, send(ssl, HttpMethod.GET, API + "/workspaces", Map.of()).status(), port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/pins", Map.of()).status(), port(ssl));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/workspaces/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }
}
