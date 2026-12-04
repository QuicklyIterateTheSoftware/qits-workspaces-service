package eu.wohlben.qits.workspaces.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.workspaces.control.GitHostToggles;
import eu.wohlben.qits.workspaces.testing.contracts.ContractRow;
import eu.wohlben.qits.workspaces.testing.contracts.ContractTable;
import eu.wohlben.qits.workspaces.testing.contracts.GoldenMasters;
import eu.wohlben.qits.workspaces.testing.contracts.GoldenMasters.Request;
import eu.wohlben.qits.workspaces.testing.contracts.GoldenMasters.Trigger;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * <b>What qits-workspaces asks qits-toggles, and why</b> (qits-3142): the githost toggle reads
 * {@link HttpGitHostToggles} makes over the real generated {@link TogglesBooleans} client. {@code
 * TogglesConsumerPactTest} runs the table against pact mock servers, and {@code
 * ConsumerPactFilesTest} writes it to {@code pacts/qits-workspaces-service_qits-toggles-service.json}.
 * Each row names its concrete slug in the path, which is how qits-toggles' retirement run sees that
 * the toggle is still read. Remove with qits-3168, together with the toggles.
 *
 * <ul>
 *   <li>{@code ensureWorkspaceContainer} — a container's creation reads {@code
 *       githost-go-agent-reads} (its clone base) and {@code githost-go-writes} (its push base);
 *   <li>{@code mergeBranch} — the mirror reads {@code githost-go-api-reads} for its fetch and
 *       {@code githost-go-writes} for the push.
 * </ul>
 */
public final class TogglesContract {

  static final String GET_TOGGLE_BOOLEAN = "getToggleBoolean";

  static final Trigger CREATE_CONTAINER = Trigger.operation("ensureWorkspaceContainer");
  static final Trigger MERGE = Trigger.operation("mergeBranch");

  /** The state's own bearer, a provider-state expression. */
  private static final Request BEARER = Request.NONE.header("Authorization", "{authorization}");

  public static final ContractTable TABLE =
      new ContractTable(
          GoldenMasters.TOGGLES,
          List.of(
              row(CREATE_CONTAINER, GitHostToggles.AGENT_READS),
              row(CREATE_CONTAINER, GitHostToggles.WRITES),
              row(MERGE, GitHostToggles.API_READS),
              row(MERGE, GitHostToggles.WRITES)));

  private TogglesContract() {}

  /** The read of {@code slug}, in qits-toggles' state {@code toggle <slug> is declared}. */
  private static ContractRow row(Trigger trigger, String slug) {
    String state = "toggle " + slug + " is declared";
    return ContractRow.of(
        trigger,
        state,
        GET_TOGGLE_BOOLEAN,
        BEARER,
        GoldenMasters.A_JSON_BODY,
        (url, params) -> {
          boolean recorded =
              GoldenMasters.json(GoldenMasters.TOGGLES, state, GET_TOGGLE_BOOLEAN).asBoolean();
          assertEquals(Optional.of(recorded), togglesAgainst(url, params).reader.read(slug));
        });
  }

  /**
   * {@link HttpGitHostToggles} against the mock server, its bearer the state's {@code
   * authorization} param without the {@code Bearer } prefix the client adds back.
   */
  static HttpGitHostToggles togglesAgainst(String mockUrl, Map<String, String> params) {
    HttpGitHostToggles toggles = new HttpGitHostToggles();
    toggles.togglesUrl = Optional.of(mockUrl);
    String token = params.get("authorization").replaceFirst("^Bearer ", "");
    toggles.bearer = () -> Optional.of(token);
    return toggles;
  }
}
