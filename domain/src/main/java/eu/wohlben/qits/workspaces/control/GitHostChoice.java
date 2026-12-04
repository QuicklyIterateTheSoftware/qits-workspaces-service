package eu.wohlben.qits.workspaces.control;

/**
 * Which githost a workspace container talks to, read from the toggles once at the container's
 * creation (qits-3147): the change takes effect at the next creation, never in a running one.
 * Remove with qits-3168.
 *
 * @param agentReadsGo clones and fetches go to the Go githost ({@link GitHostToggles#AGENT_READS})
 * @param writesGo pushes go to the Go githost ({@link GitHostToggles#WRITES})
 */
public record GitHostChoice(boolean agentReadsGo, boolean writesGo) {

  /** Both off: the container env is exactly what it was before the toggles. */
  public static final GitHostChoice OFF = new GitHostChoice(false, false);

  /** The toggles' answer now; {@link #OFF} when no toggles are wired. */
  static GitHostChoice read(GitHostToggles toggles) {
    if (toggles == null) {
      return OFF;
    }
    return new GitHostChoice(
        toggles.on(GitHostToggles.AGENT_READS), toggles.on(GitHostToggles.WRITES));
  }
}
