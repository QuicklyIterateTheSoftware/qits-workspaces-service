package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.workspaces.entity.Workspace;
import eu.wohlben.qits.workspaces.entity.WorkspacePlacement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The lease spec (qits-851, qits-799, qits-802, epic qits-1481): {@code LeaseSpec{image, env, user,
 * limits}} with the DIRECT spec's identity, behaviour, handshake and home environment, every address
 * off the {@link WorkspaceAddressPlane}, the row's workspace token, the public image, user 1000 and
 * the configured limits — and none of the wire aliases a DIRECT container carries, nor any env key
 * the WORKSPACE slot policy owns. Plain JUnit over the golden test's fixture, so the DIRECT spec it is compared
 * with is the pinned one.
 */
class RunnerWorkspaceSpecsTest {

  private static Workspace row() {
    Workspace row = new Workspace();
    row.id = 7L;
    row.repositoryId = "repo12345678abc";
    row.workspaceId = "work";
    row.branch = "task/a";
    row.parent = "epic/b";
    row.entityId = "qits-614";
    row.placement = WorkspacePlacement.TARGET;
    row.commissionedTokenId = "tok-id-7";
    row.commissionedTokenSubject = "tok-workspace-7";
    row.commissionedToken = "qits_tok_seven";
    return row;
  }

  /** The plane every case composes from: a public domain other than the fixture factory's own. */
  private static final WorkspaceAddressPlane PLANE =
      WorkspaceAddressPlane.of("wohlben.eu", List.of("registry.dev.localhost:8080"));

  private static RunnerLaunchSpec spec() {
    return specs(WorkspaceContainerFactoryGoldenSpecTest.factory()).compose(row(), PLANE);
  }

  private static RunnerWorkspaceSpecs specs(WorkspaceContainerFactory factory) {
    RunnerWorkspaceSpecs specs = new RunnerWorkspaceSpecs();
    specs.factory = factory;
    return specs;
  }

  @Test
  void composesThePublicImageTheImagesUserAndTheConfiguredLimits() {
    RunnerLaunchSpec spec = spec();

    assertEquals("registry.qits.wohlben.eu/qits/workspace:2026.1001.120000", spec.image());
    assertEquals("1000", spec.user(), "never root: the workspace image's own user");
    assertEquals(new RunnerLaunchSpec.Limits("4g", "8g", "4096", "2", 600), spec.limits());
  }

  /** The WORKSPACE slot policy's keys: qits-system refuses a lease naming one. */
  @Test
  void carriesNoEnvKeyTheSlotPolicyOwns() {
    for (String key : List.of("HOME", "CLAUDE_CONFIG_DIR", "BUILDKIT_HOST")) {
      assertFalse(spec().env().containsKey(key), key);
    }
    assertEquals("/claude-home/.kimi-code", spec().env().get("KIMI_CODE_HOME"));
  }

  @Test
  void carriesExactlyTheDirectSpecsIdentityBehaviourAndHomeEnvironment() {
    WorkspaceContainerFactory factory = WorkspaceContainerFactoryGoldenSpecTest.factory();
    RunnerLaunchSpec spec = specs(factory).compose(row(), PLANE);
    Map<String, String> direct =
        factory.forWorkspace("repo12345678abc", "work", 7L, "task/a", "epic/b", "qits-614").env();

    List<String> addresses =
        List.of(
            "QITS_WORKSPACE_DAEMON_URL",
            "QITS_PLATFORM_MCP_URL",
            "QITS_WORKSPACE_DAEMON_GIT_BASE_URL",
            "QITS_WORKSPACE_DAEMON_GIT_PUSH_URL");
    List<String> paths =
        List.of("QITS_WORKSPACE_DAEMON_API_BASE_PATH");
    List<String> identity =
        List.of(
            "TZ",
            "QITS_WORKSPACE_DAEMON_WORKSPACE_ID",
            "QITS_WORKSPACE_DAEMON_REPOSITORY_ID",
            "QITS_WORKSPACE_DAEMON_PROJECT_ID",
            "QITS_WORKSPACE_DAEMON_REPO_NAME",
            "QITS_WORKSPACE_DAEMON_AUTO_PUSH_ENABLED");
    List<String> credential =
        List.of("QITS_TOKEN", "QITS_TOKEN_SUBJECT", "GIT_CONFIG_GLOBAL", "QITS_GIT_AUTH_HOST");
    List<String> home =
        List.of(
            "GIT_AUTHOR_NAME",
            "GIT_AUTHOR_EMAIL",
            "GIT_COMMITTER_NAME",
            "GIT_COMMITTER_EMAIL",
            "KIMI_CODE_HOME",
            "MAVEN_OPTS",
            "npm_config_store_dir");
    List<String> expected = new java.util.ArrayList<>();
    expected.add("TZ");
    expected.addAll(addresses);
    expected.addAll(paths);
    expected.addAll(identity.subList(1, identity.size()));
    expected.add("QITS_WORKSPACE_DAEMON_API_TOKEN");
    expected.addAll(credential);
    expected.addAll(home);
    expected.add("QITS_DOMAIN");
    assertEquals(expected, List.copyOf(spec.env().keySet()), "the lease env is these, in order");
    List<String> shared = new java.util.ArrayList<>(identity);
    shared.addAll(paths);
    shared.add("QITS_WORKSPACE_DAEMON_API_TOKEN");
    shared.addAll(home);
    for (String key : shared) {
      assertTrue(direct.containsKey(key), key);
      assertEquals(direct.get(key), spec.env().get(key), key);
    }
    // The addresses are the DIRECT spec's keys with the plane's values, and the domain is the
    // plane's — the fixture factory's own (example.eu) is the DIRECT spec's.
    Map<String, String> env = spec.env();
    assertEquals("wss://workspaces.qits.wohlben.eu/workspaces/daemon/7", env.get(addresses.get(0)));
    assertEquals("https://mcp.qits.wohlben.eu/mcp", spec.env().get(addresses.get(1)));
    assertEquals("https://githost.qits.wohlben.eu/git", spec.env().get(addresses.get(2)));
    assertEquals("https://githost.qits.wohlben.eu/git", spec.env().get(addresses.get(3)));
    assertEquals("wohlben.eu", spec.env().get("QITS_DOMAIN"));
    for (String key : addresses) {
      assertTrue(direct.containsKey(key), key);
    }
  }

  // --- the githost toggles (qits-3147, remove with qits-3168) --------------------------------------

  private static RunnerLaunchSpec specWithToggles(java.util.Set<String> on) {
    WorkspaceContainerFactory factory = WorkspaceContainerFactoryGoldenSpecTest.factory();
    factory.gitHostToggles = StubInstance.<GitHostToggles>of(on::contains);
    return specs(factory).compose(row(), PLANE);
  }

  @Test
  void withEveryToggleOffTheLeaseEnvIsExactlyTodays() {
    assertEquals(spec().env(), specWithToggles(java.util.Set.of()).env());
  }

  @Test
  void agentReadsMoveTheCloneBaseAndTheHelpersHostAndKeepTheOtherOneAnswered() {
    Map<String, String> env = specWithToggles(java.util.Set.of(GitHostToggles.AGENT_READS)).env();

    assertEquals("https://githost-go.qits.wohlben.eu/git", env.get("QITS_WORKSPACE_DAEMON_GIT_BASE_URL"));
    // Agent reads move no pushes: the push base stays today's githost.
    assertEquals(
        "https://githost.qits.wohlben.eu/git", env.get("QITS_WORKSPACE_DAEMON_GIT_PUSH_URL"));
    assertEquals("githost-go.qits.wohlben.eu", env.get("QITS_GIT_AUTH_HOST"));
    assertEquals("githost.qits.wohlben.eu", env.get("QITS_GIT_AUTH_EXTRA_HOSTS"));
  }

  @Test
  void writesAddAPushBaseAndTheGoHostToTheHelper() {
    Map<String, String> env = specWithToggles(java.util.Set.of(GitHostToggles.WRITES)).env();

    assertEquals("https://githost.qits.wohlben.eu/git", env.get("QITS_WORKSPACE_DAEMON_GIT_BASE_URL"));
    assertEquals(
        "https://githost-go.qits.wohlben.eu/git", env.get("QITS_WORKSPACE_DAEMON_GIT_PUSH_URL"));
    assertEquals("githost.qits.wohlben.eu", env.get("QITS_GIT_AUTH_HOST"));
    assertEquals("githost-go.qits.wohlben.eu", env.get("QITS_GIT_AUTH_EXTRA_HOSTS"));
    List<String> keys = List.copyOf(env.keySet());
    assertEquals(
        keys.indexOf("QITS_WORKSPACE_DAEMON_GIT_BASE_URL") + 1,
        keys.indexOf("QITS_WORKSPACE_DAEMON_GIT_PUSH_URL"),
        "the push base right after the clone base");
  }

  @Test
  void bothTogglesPutEveryGitCallOnTheGoHost() {
    Map<String, String> env =
        specWithToggles(java.util.Set.of(GitHostToggles.AGENT_READS, GitHostToggles.WRITES)).env();

    assertEquals("https://githost-go.qits.wohlben.eu/git", env.get("QITS_WORKSPACE_DAEMON_GIT_BASE_URL"));
    assertEquals(
        "https://githost-go.qits.wohlben.eu/git", env.get("QITS_WORKSPACE_DAEMON_GIT_PUSH_URL"));
    assertEquals("githost-go.qits.wohlben.eu", env.get("QITS_GIT_AUTH_HOST"));
  }

  @Test
  void aTokenHoldingDirectRowFollowsTheTogglesToo() {
    WorkspaceContainerFactory factory = WorkspaceContainerFactoryGoldenSpecTest.factory();
    factory.credentials =
        WorkspaceContainerFactoryGoldenSpecTest.tokenHolding("qits_tok_x", "tok-workspace-x");
    factory.gitHostToggles =
        StubInstance.<GitHostToggles>of(java.util.Set.of(GitHostToggles.WRITES)::contains);
    Map<String, String> env =
        factory.forWorkspace("repo12345678abc", "work", 7L, "task/a", "epic/b", "qits-614").env();

    assertTrue(
        env.get("QITS_WORKSPACE_DAEMON_GIT_PUSH_URL").startsWith("https://githost-go.qits."),
        String.valueOf(env));
    assertTrue(env.get("QITS_GIT_AUTH_EXTRA_HOSTS").startsWith("githost-go.qits."));
  }

  /**
   * qits-799's acceptance: no network and no extra host (the record has no field for either), no
   * wire alias, internal name or local spelling in any value, and the image on the public registry.
   */
  @Test
  void aLeaseSpecNamesOnlyPublicEdgeHosts() {
    RunnerLaunchSpec spec = spec();

    for (Map.Entry<String, String> e : spec.env().entrySet()) {
      assertFalse(e.getValue().contains("-qits-"), e.toString());
      assertFalse(e.getValue().contains(".internal"), e.toString());
      assertFalse(e.getValue().contains(".localhost"), e.toString());
      assertFalse(
          e.getValue().startsWith("http://") || e.getValue().startsWith("ws://"), e.toString());
    }
    assertTrue(spec.image().startsWith("registry.qits.wohlben.eu/"), spec.image());
    assertFalse(
        java.util.Arrays.stream(RunnerLaunchSpec.class.getRecordComponents())
            .map(java.lang.reflect.RecordComponent::getName)
            .anyMatch(n -> n.equals("network") || n.equals("addHosts")));
  }

  /** The DIRECT spec of the same row still carries its network and its extra host: untouched. */
  @Test
  void theDirectSpecOfTheSameRowKeepsItsNetworkAndExtraHost() {
    WorkspaceContainer direct =
        WorkspaceContainerFactoryGoldenSpecTest.factory()
            .forWorkspace("repo12345678abc", "work", 7L, "task/a", "epic/b", "qits-614");

    assertEquals("qits-net", direct.network());
    assertEquals(List.of("host.docker.internal:host-gateway"), List.copyOf(direct.addHosts()));
    assertEquals(
        "ws://qits:8080/workspaces/daemon/7", direct.env().get("QITS_WORKSPACE_DAEMON_URL"));
  }

  /**
   * qits-802: the credential is the row's token, with the git helper told the plane's githost, and
   * nothing a container would mint with — no client pair, no token url, no audience.
   */
  @Test
  void carriesTheRowsTokenAndNothingToMintWith() {
    Map<String, String> env = spec().env();

    assertEquals("qits_tok_seven", env.get("QITS_TOKEN"));
    assertEquals("tok-workspace-7", env.get("QITS_TOKEN_SUBJECT"));
    assertEquals("/etc/qits-gitconfig", env.get("GIT_CONFIG_GLOBAL"));
    assertEquals("githost.qits.wohlben.eu", env.get("QITS_GIT_AUTH_HOST"));
    for (String key :
        List.of(
            "QITS_COMMISSIONED_CLIENT_ID",
            "QITS_COMMISSIONED_CLIENT_SECRET",
            "QITS_GIT_AUTH_TOKEN_URL",
            "QITS_GIT_AUTH_AUDIENCE",
            "QITS_WORKSPACE_DAEMON_AUTH_TOKEN_URL",
            "QITS_WORKSPACE_DAEMON_AUTH_AUDIENCE")) {
      assertFalse(env.containsKey(key), key);
    }
  }

  /**
   * A DIRECT row holding a workspace token (qits-1084) carries the lease's credential keys, in the
   * same order and with the same values for the same token: the one credential either placement is
   * given, written by the one method ({@link WorkspaceContainerFactory#tokenEnv}).
   */
  @Test
  void aTokenHoldingDirectRowCarriesTheLeasesCredentialKeys() {
    WorkspaceContainerFactory factory = WorkspaceContainerFactoryGoldenSpecTest.factory();
    factory.credentials =
        WorkspaceContainerFactoryGoldenSpecTest.tokenHolding("qits_tok_seven", "tok-workspace-7");
    Map<String, String> direct =
        factory.forWorkspace("repo12345678abc", "work", 7L, "task/a", "epic/b", "qits-614").env();
    Map<String, String> runner = specs(factory).compose(row(), PLANE).env();

    List<String> credential =
        List.of("QITS_TOKEN", "QITS_TOKEN_SUBJECT", "GIT_CONFIG_GLOBAL", "QITS_GIT_AUTH_HOST");
    for (String key : List.of("QITS_TOKEN", "QITS_TOKEN_SUBJECT", "GIT_CONFIG_GLOBAL")) {
      assertEquals(runner.get(key), direct.get(key), key);
    }
    assertEquals(
        credential,
        direct.keySet().stream().filter(credential::contains).toList(),
        "the DIRECT spec writes them in the lease's order");
    for (String key : direct.keySet()) {
      assertFalse(key.startsWith("QITS_COMMISSIONED_"), key);
    }
  }

  /** A row with no token composes no credential at all, never half of one. */
  @Test
  void aRowWithNoTokenCarriesNoCredential() {
    Workspace row = row();
    row.commissionedTokenId = null;
    row.commissionedTokenSubject = null;
    row.commissionedToken = null;
    RunnerLaunchSpec spec =
        specs(WorkspaceContainerFactoryGoldenSpecTest.factory()).compose(row, PLANE);

    for (String key : spec.env().keySet()) {
      assertFalse(key.startsWith("QITS_GIT_AUTH_"), key);
      assertFalse(key.startsWith("QITS_COMMISSIONED_"), key);
      assertFalse(key.startsWith("QITS_WORKSPACE_DAEMON_AUTH_"), key);
      assertFalse(key.startsWith("QITS_TOKEN"), key);
      assertFalse(key.equals("GIT_CONFIG_GLOBAL"), key);
    }
    // The record has no field for a mount, a network, an extra host or the docker socket: those
    // are the slot policy's. The component list says so.
    assertEquals(
        List.of("image", "env", "user", "limits"),
        java.util.Arrays.stream(RunnerLaunchSpec.class.getRecordComponents())
            .map(java.lang.reflect.RecordComponent::getName)
            .toList());
  }

  @Test
  void refusesToComposeWithoutAPlane() {
    assertThrows(
        IllegalStateException.class,
        () -> specs(WorkspaceContainerFactoryGoldenSpecTest.factory()).compose(row(), null));
  }

  // --- the platform CA's anchors (qits-2634) ------------------------------------------------------

  private static final String PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";

  /** A lease asked for while a bundle is held carries it, after QITS_DOMAIN. */
  @Test
  void aLeaseCarriesTheBundleHeldWhenItIsAskedFor() {
    RunnerWorkspaceSpecs specs = specs(WorkspaceContainerFactoryGoldenSpecTest.factory());
    specs.trustAnchors = StubInstance.<TrustAnchorSource>of(() -> Optional.of(PEM));

    Map<String, String> env = specs.compose(row(), PLANE).env();

    assertEquals(PEM, env.get(TrustAnchorSource.ENV));
    List<String> keys = List.copyOf(env.keySet());
    assertEquals(
        keys.indexOf("QITS_DOMAIN") + 1, keys.indexOf(TrustAnchorSource.ENV), "after QITS_DOMAIN");
  }

  /**
   * No bundle held — no source wired, one that answers empty or blank, one that throws — leaves the
   * variable out, and the rest of the spec exactly as it was before anchors existed.
   */
  @Test
  void noBundleLeavesTheVariableOutAndTheSpecAsItWas() {
    RunnerLaunchSpec before =
        specs(WorkspaceContainerFactoryGoldenSpecTest.factory()).compose(row(), PLANE);
    for (jakarta.enterprise.inject.Instance<TrustAnchorSource> source :
        List.of(
            StubInstance.<TrustAnchorSource>empty(),
            StubInstance.<TrustAnchorSource>of(Optional::empty),
            StubInstance.<TrustAnchorSource>of(() -> Optional.of("  ")),
            StubInstance.<TrustAnchorSource>of(
                () -> {
                  throw new IllegalStateException("unreadable");
                }))) {
      RunnerWorkspaceSpecs specs = specs(WorkspaceContainerFactoryGoldenSpecTest.factory());
      specs.trustAnchors = source;

      RunnerLaunchSpec spec = specs.compose(row(), PLANE);

      assertFalse(spec.env().containsKey(TrustAnchorSource.ENV), spec.env().toString());
      assertEquals(before, spec);
    }
  }
}
