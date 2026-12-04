package eu.wohlben.qits.workspaces.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** qits-3142: a githost toggle is off unless qits-toggles says on, and a flip lands within seconds. */
class HttpGitHostTogglesTest {

  private final AtomicLong now = new AtomicLong();
  private final AtomicInteger reads = new AtomicInteger();

  private HttpGitHostToggles toggles(HttpGitHostToggles.Reader reader) {
    HttpGitHostToggles toggles = new HttpGitHostToggles();
    toggles.clock = now::get;
    toggles.reader =
        slug -> {
          reads.incrementAndGet();
          return reader.read(slug);
        };
    return toggles;
  }

  @Test
  void aToggleThatAnswersFalseIsOff() {
    assertFalse(toggles(slug -> Optional.of(false)).on("githost-go-writes"));
  }

  @Test
  void aToggleThatAnswersTrueIsOn() {
    assertTrue(toggles(slug -> Optional.of(true)).on("githost-go-writes"));
  }

  @Test
  void aFailedReadIsOff() {
    assertFalse(
        toggles(
                slug -> {
                  throw new java.net.http.HttpTimeoutException("timed out");
                })
            .on("githost-go-writes"));
  }

  @Test
  void anUnconfiguredOrUnreadableToggleIsOff() {
    assertFalse(toggles(slug -> Optional.empty()).on("githost-go-writes"));
    HttpGitHostToggles blank = new HttpGitHostToggles();
    blank.togglesUrl = Optional.of(" ");
    assertFalse(blank.on("githost-go-writes"), "a blank url never dials");
  }

  @Test
  void anAnswerIsKeptOnlyAFewSeconds() {
    AtomicInteger answer = new AtomicInteger(1);
    HttpGitHostToggles toggles = toggles(slug -> Optional.of(answer.get() == 1));

    assertTrue(toggles.on("githost-go-writes"));
    answer.set(0);
    now.addAndGet(HttpGitHostToggles.CACHE.toNanos() - 1);
    assertTrue(toggles.on("githost-go-writes"), "still the kept answer");
    now.addAndGet(1);
    assertFalse(toggles.on("githost-go-writes"), "the flip back lands once the answer is stale");
    assertEquals(2, reads.get());
  }
}
