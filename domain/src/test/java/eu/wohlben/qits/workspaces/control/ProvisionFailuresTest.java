package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** {@link ProvisionFailures} (qits-3007): how provision failures in a row are counted. */
class ProvisionFailuresTest {

  @Test
  void idsAndNumbersDoNotMakeADifferentCause() {
    assertEquals(
        ProvisionFailures.cause("Workspace ws-1a2b did not finish provisioning within 600s"),
        ProvisionFailures.cause("Workspace ws-9f did not finish provisioning within 900s"));
    assertEquals(
        "lease <id> failed",
        ProvisionFailures.cause("lease 01a2335a-a452-745c-a451-072e7de330ed failed"));
    assertEquals("it failed to start", ProvisionFailures.cause(null));
    assertEquals("it failed to start", ProvisionFailures.cause("  "));
  }

  @Test
  void theSameCauseCountsUpAndAnotherStartsAgain() {
    assertEquals(1, ProvisionFailures.next(0, null, "a"));
    assertEquals(3, ProvisionFailures.next(2, "a", "a"));
    assertEquals(1, ProvisionFailures.next(2, "a", "b"));
  }

  @Test
  void theSlotsKeepTheNewestOfTheSameCause() {
    assertEquals("7", ProvisionFailures.slots(null, false, 7L));
    assertEquals("5,7", ProvisionFailures.slots("5", true, 7L));
    assertEquals("7", ProvisionFailures.slots("5", false, 7L));
    String full = "1,2,3,4,5,6,7,8,9,10";
    assertEquals("2,3,4,5,6,7,8,9,10,11", ProvisionFailures.slots(full, true, 11L));
    assertEquals("workspace 5, workspace 7", ProvisionFailures.describeSlots("5,7"));
  }
}
