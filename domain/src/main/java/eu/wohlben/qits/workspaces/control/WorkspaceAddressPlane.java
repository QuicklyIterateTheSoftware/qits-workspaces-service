package eu.wohlben.qits.workspaces.control;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * <b>Every address a workspace container that reaches the platform through the edge is told</b> —
 * every TARGET-placed one, and a DIRECT one holding a workspace token (qits-1084) — as one value, composed from the
 * platform's public domain and nothing else (qits-625, qits-799). qits-ci's {@code StepAddressPlane}
 * is the shape.
 *
 * <p><b>One plane, the edge.</b> A runner's node has no qits-net and no internal DNS, so every
 * address is the PUBLIC name of the service that answers it, {@code <host>.qits.<domain>}, reached
 * through the platform edge. There is no docker network to join and no extra host to add, and no
 * idp token url is composed: nothing in a token-holding container mints. A DIRECT container that
 * holds no credential is not composed from this record at all; one that holds a workspace token
 * (an admin or editor row on an edge plane, qits-1084) takes its four addresses from it through
 * {@link WorkspaceContainerFactory#addressEnv}, because the token only works through the edge, and
 * keeps everything else DIRECT — qits-net, the extra host, the docker socket, the editor block.
 *
 * <p><b>The paths are the services' own routes, spelled here as constants</b>, each naming the route
 * that serves it; the platform project carries no environment label, so the host is {@code
 * <app>.qits.<domain>}.
 *
 * <p>Pure: strings in, strings out, no I/O and no config of its own. {@link WorkspaceAddressPlanes}
 * builds the configured one.
 *
 * @param domain {@code $QITS_DOMAIN}: the bare public domain every address is composed from,
 *     lower-cased and without outer dots
 * @param registrySpellings every host that names the platform's own registry, lower case; an image
 *     reference naming one of them is pulled from {@code registry.qits.<domain>}
 * @param git which githost the container's clones and pushes go to (qits-3147), {@link
 *     GitHostChoice#OFF} unless {@link #withGit} set it at the container's creation
 */
public record WorkspaceAddressPlane(
    String domain, List<String> registrySpellings, GitHostChoice git) {

  /** The platform's own project: the second label of every platform application's host. */
  static final String PLATFORM_PROJECT = "qits";

  /**
   * qits-workspaces' {@code DaemonControlSocket} ({@code @WebSocket(path =
   * "/workspaces/daemon/{id}")}): the socket the in-container daemon dials home on.
   */
  static final String DAEMON_SOCKET_PATH = "/workspaces/daemon/";

  /** qits-githost's root-level prefix, passed through the edge verbatim: the clone base. */
  static final String GIT_PATH = "/git";

  /** qits-platform-access-mcp-service's central qits CLI MCP server (epic qits-630). */
  static final String PLATFORM_MCP_PATH = "/mcp";

  static final String WORKSPACES_HOST = "workspaces";
  static final String GITHOST_HOST = "githost";

  /** The Go githost's own host while both githosts run (epic qits-3133); remove with qits-3168. */
  static final String GITHOST_GO_HOST = "githost-go";
  static final String PLATFORM_MCP_HOST = "mcp";
  static final String REGISTRY_HOST = "registry";

  public WorkspaceAddressPlane {
    registrySpellings = List.copyOf(registrySpellings);
    git = git == null ? GitHostChoice.OFF : git;
  }

  public WorkspaceAddressPlane(String domain, List<String> registrySpellings) {
    this(domain, registrySpellings, GitHostChoice.OFF);
  }

  /** This plane with the githost choice read at a container's creation (qits-3147). */
  public WorkspaceAddressPlane withGit(GitHostChoice choice) {
    return new WorkspaceAddressPlane(domain, registrySpellings, choice);
  }

  /**
   * The plane for {@code domain}, recognising an image as the platform's by {@code
   * registrySpellings} (hosts, any case; blanks ignored).
   *
   * @throws EdgePlaneUnconfigured when {@code domain} is blank, has no dot, or is {@code localhost}
   *     or ends in {@code .localhost}: no runner's node reaches the platform by such a name
   */
  public static WorkspaceAddressPlane of(String domain, List<String> registrySpellings) {
    String folded =
        domain == null
            ? ""
            : domain.trim().toLowerCase(Locale.ROOT).replaceAll("^\\.+|\\.+$", "");
    if (folded.isEmpty()
        || folded.indexOf('.') < 0
        || folded.equals("localhost")
        || folded.endsWith(".localhost")) {
      throw new EdgePlaneUnconfigured(domain == null ? "" : domain.trim());
    }
    List<String> spellings = new ArrayList<>();
    if (registrySpellings != null) {
      for (String host : registrySpellings) {
        if (host != null && !host.isBlank()) {
          String h = host.trim().toLowerCase(Locale.ROOT);
          if (!spellings.contains(h)) {
            spellings.add(h);
          }
        }
      }
    }
    return new WorkspaceAddressPlane(folded, spellings);
  }

  /**
   * {@code wss://workspaces.qits.<d>/workspaces/daemon/<rowId>}: {@code QITS_WORKSPACE_DAEMON_URL}.
   */
  public String daemonUrl(long rowId) {
    return "wss://" + host(WORKSPACES_HOST) + DAEMON_SOCKET_PATH + rowId;
  }

  /**
   * {@code https://githost.qits.<d>/git}: {@code QITS_WORKSPACE_DAEMON_GIT_BASE_URL}; the Go
   * githost's ({@code githost-go}) while {@link GitHostChoice#agentReadsGo} (qits-3147).
   */
  public String gitBaseUrl() {
    return "https://" + gitAuthHost() + GIT_PATH;
  }

  /**
   * {@code QITS_WORKSPACE_DAEMON_GIT_PUSH_URL}, where the daemon and the agents push (qits-3148),
   * set at every creation: {@code https://githost-go.qits.<d>/git} while {@link
   * GitHostChoice#writesGo}, else {@code https://githost.qits.<d>/git}, today's githost. Only
   * githost-go-writes moves it, so agent reads move no pushes. Remove with qits-3168.
   */
  public String gitPushUrl() {
    return "https://" + host(git.writesGo() ? GITHOST_GO_HOST : GITHOST_HOST) + GIT_PATH;
  }

  /**
   * {@code githost.qits.<d>}: the authority the image's git credential helper answers for ({@code
   * QITS_GIT_AUTH_HOST}) — a bare host, no scheme and no path, which is what the helper compares
   * git's request with. The clone base's host, so the Go githost's while {@link
   * GitHostChoice#agentReadsGo}.
   */
  public String gitAuthHost() {
    return host(git.agentReadsGo() ? GITHOST_GO_HOST : GITHOST_HOST);
  }

  /**
   * The other githost while either base is the Go githost ({@code QITS_GIT_AUTH_EXTRA_HOSTS},
   * qits-3153): the helper then answers both. Empty while both toggles are off.
   */
  public Optional<String> gitAuthExtraHosts() {
    if (git.agentReadsGo()) {
      return Optional.of(host(GITHOST_HOST));
    }
    return git.writesGo() ? Optional.of(host(GITHOST_GO_HOST)) : Optional.empty();
  }

  /** {@code https://mcp.qits.<d>/mcp}: {@code QITS_PLATFORM_MCP_URL}. */
  public String platformMcpUrl() {
    return "https://" + host(PLATFORM_MCP_HOST) + PLATFORM_MCP_PATH;
  }

  /**
   * {@code image} as a runner pulls it: when its registry host (its first path segment) is one of
   * {@link #registrySpellings}, that host swapped for {@code registry.qits.<d>} with the path, tag
   * and {@code @sha256:} digest kept byte for byte — a digest is content-addressed, so it names the
   * same bytes at either address. Anything else ({@code docker.io/…}, {@code alpine:3}) is somebody
   * else's store and is returned exactly as given.
   */
  public String imageReference(String image) {
    if (image == null) {
      return null;
    }
    int slash = image.indexOf('/');
    if (slash <= 0) {
      return image;
    }
    String registry = image.substring(0, slash);
    if (!registrySpellings.contains(registry.toLowerCase(Locale.ROOT))) {
      return image;
    }
    return host(REGISTRY_HOST) + image.substring(slash);
  }

  /** {@code qits.<d>}: the platform's own domain, the one its hosts and mail names sit under. */
  public String platformDomain() {
    return PLATFORM_PROJECT + "." + domain;
  }

  private String host(String app) {
    return app + "." + PLATFORM_PROJECT + "." + domain;
  }
}
