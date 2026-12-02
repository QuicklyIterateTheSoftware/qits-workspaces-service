package eu.wohlben.qits.workspaces.daemonhost;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.workspaces.control.ProvisionResult;
import eu.wohlben.qits.workspaces.daemonhost.WorkspaceDaemonRegistry.PendingProvision;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * qits-3001: a provision is given up for silence, not for taking long. A flat ten-minute deadline
 * failed a qits-qits self-clone that was still moving, and every retry started from zero.
 */
class ProvisionDeadlineTest {

  private final ScheduledExecutorService daemon = Executors.newSingleThreadScheduledExecutor();

  @AfterEach
  void stop() {
    daemon.shutdownNow();
  }

  @Test
  @Timeout(10)
  void aProvisionThatKeepsReportingOutlivesTheFloorAndTheIdleWindow() throws Exception {
    PendingProvision pending = new PendingProvision();
    daemon.scheduleAtFixedRate(pending::progressed, 20, 20, TimeUnit.MILLISECONDS);
    daemon.schedule(
        () -> pending.future.complete(ProvisionResult.ok("cafebabe")), 600, TimeUnit.MILLISECONDS);

    ProvisionResult result =
        WorkspaceDaemonRegistry.awaitProgressing(
            pending, Duration.ofMillis(100), Duration.ofMillis(150), Duration.ofSeconds(5));

    assertTrue(result.ok(), result.message());
  }

  @Test
  @Timeout(10)
  void aSilentProvisionIsGivenUpOnceTheFloorAndTheIdleWindowHavePassed() throws Exception {
    PendingProvision pending = new PendingProvision();
    long started = System.nanoTime();

    ProvisionResult result =
        WorkspaceDaemonRegistry.awaitProgressing(
            pending, Duration.ofMillis(300), Duration.ofMillis(100), Duration.ofSeconds(5));

    long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertFalse(result.ok());
    assertTrue(result.message().contains("reported nothing"), result.message());
    assertTrue(waitedMs >= 300, "the floor holds even for a silent daemon: " + waitedMs);
    assertTrue(waitedMs < 3000, "silence ends it well before the cap: " + waitedMs);
  }

  @Test
  @Timeout(10)
  void silenceAfterProgressEndsItOneIdleWindowLater() throws Exception {
    PendingProvision pending = new PendingProvision();
    var ticking = daemon.scheduleAtFixedRate(pending::progressed, 20, 20, TimeUnit.MILLISECONDS);
    daemon.schedule(() -> ticking.cancel(false), 400, TimeUnit.MILLISECONDS);
    long started = System.nanoTime();

    ProvisionResult result =
        WorkspaceDaemonRegistry.awaitProgressing(
            pending, Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofSeconds(5));

    long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    assertFalse(result.ok());
    assertTrue(waitedMs >= 550, "progress until 400 ms, then one 200 ms window: " + waitedMs);
  }

  @Test
  @Timeout(10)
  void theCapEndsEvenAProvisionThatNeverStopsReporting() throws Exception {
    PendingProvision pending = new PendingProvision();
    daemon.scheduleAtFixedRate(pending::progressed, 10, 10, TimeUnit.MILLISECONDS);

    ProvisionResult result =
        WorkspaceDaemonRegistry.awaitProgressing(
            pending, Duration.ofMillis(100), Duration.ofMillis(100), Duration.ofMillis(500));

    assertFalse(result.ok());
    assertTrue(result.message().contains("within"), result.message());
    assertFalse(result.message().contains("reported nothing"), result.message());
  }
}
