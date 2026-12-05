package eu.wohlben.qits.workspaces.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

  @Test
  void aCorruptCloneDiscardsTheVolumeAndADeadlineKeepsIt() {
    // qits-3002: what a failed slot's volume is kept for, and what it is discarded for.
    assertFalse(
        ProvisionFailures.discardsVolume(
            "Workspace ws-1abc did not finish provisioning within 600s"));
    assertFalse(ProvisionFailures.discardsVolume("git clone exited 128 (http://h/git/p/w)"));
    assertFalse(ProvisionFailures.discardsVolume(null));
    assertTrue(
        ProvisionFailures.discardsVolume(
            "the existing checkout at /workspace is not a usable checkout: it has no HEAD commit"));
    assertTrue(
        ProvisionFailures.discardsVolume(
            "could not align the existing checkout with its project-scoped origin"));
    assertTrue(ProvisionFailures.discardsVolume("fatal: loose object abc is CORRUPT"));
    assertTrue(ProvisionFailures.discardsVolume("fatal: not a git repository: /workspace/.git"));
  }

  @Test
  void theLastSlotIsTheNewest() {
    assertEquals(7L, ProvisionFailures.lastSlot("5,7"));
    assertEquals(7L, ProvisionFailures.lastSlot("7"));
    assertNull(ProvisionFailures.lastSlot(null));
    assertNull(ProvisionFailures.lastSlot("x"));
  }
}
