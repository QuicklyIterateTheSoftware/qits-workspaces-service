package eu.wohlben.qits.workspaces.ingress;

import eu.wohlben.qits.archrules.NecessaryTestProfileDuplication;
import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/**
 * A deployment with {@code tls: wildcard} on the domain {@code example.test}, as production runs
 * it: the machine-token gate and the oidc tenant on ({@code %test} turns both off), and the tenant
 * and the ingress gate at one mock idp. The deployer's variables come from {@link
 * DirectIngressResource}, which Quarkus applies at run time only, so the build behind this profile
 * is the same build that runs behind the edge. The overrides here make the tests fast and turn the
 * tenant on; none of them turns direct ingress on.
 *
 * <p><b>Why it cannot be merged into another profile</b> (NecessaryTestProfileDuplication): its
 * test resource sets the certificate and key, and with them the library listens on a second port
 * with TLS and puts the gate in front of every route. A suite that ran under it would have every
 * one of its anonymous requests refused, and no other profile here may run with the gate on.
 */
public class DirectIngressProfile implements QuarkusTestProfile, NecessaryTestProfileDuplication {

  static final String DOMAIN = "example.test";

  static final String HOST = "workspaces.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.auth.machine.required", "true",
        "%test.qits.auth.machine.required", "true",
        "%test.quarkus.oidc.tenant-enabled", "true",
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.idp.retry-window", "1s");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(DirectIngressResource.class));
  }
}
