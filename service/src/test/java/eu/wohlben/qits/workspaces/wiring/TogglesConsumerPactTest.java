package eu.wohlben.qits.workspaces.wiring;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/**
 * <b>The consumer half of the qits-toggles contract</b> (qits-3142): every row of {@link
 * TogglesContract}, each made by {@link HttpGitHostToggles} over the real generated {@link
 * TogglesBooleans} client against a pact mock server of its own. A {@code @QuarkusTest}, for {@code
 * CiConsumerPactTest}'s reason: the reactive REST client is built only inside a running application.
 * Remove with qits-3168.
 */
@QuarkusTest
public class TogglesConsumerPactTest {

  @Test
  public void everyRowIsWhatTheToggleReadAsksAndUnderstands() {
    TogglesContract.TABLE.verifyLive();
  }
}
