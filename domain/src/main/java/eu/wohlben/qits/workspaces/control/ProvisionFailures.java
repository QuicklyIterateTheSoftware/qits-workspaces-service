package eu.wohlben.qits.workspaces.control;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The rules an agent's provision failures in a row are counted by (qits-3007), as plain functions.
 * {@link AgentService} applies them to the row it locks; a test applies them to values.
 */
final class ProvisionFailures {

  /** At most this many workspace rows are kept in {@code provision_failure_slots}. */
  static final int SLOTS_KEPT = 10;

  private static final Pattern UUID_LIKE =
      Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  /** A workspace id as the runner names it, {@code ws-} and a hex suffix. */
  private static final Pattern WORKSPACE_NAME = Pattern.compile("\\bws-[0-9a-zA-Z]+");

  private static final Pattern NUMBER = Pattern.compile("\\d+");

  private static final Pattern SPACE = Pattern.compile("\\s+");

  private ProvisionFailures() {}

  /**
   * The cause a slot's runtime error counts as: ids, workspace names and numbers normalised away,
   * so two slots failing the same way read as one cause. "it failed to start" for no error at all.
   */
  static String cause(String runtimeError) {
    if (runtimeError == null || runtimeError.isBlank()) {
      return "it failed to start";
    }
    String cause = UUID_LIKE.matcher(runtimeError).replaceAll("<id>");
    cause = WORKSPACE_NAME.matcher(cause).replaceAll("ws-<id>");
    cause = NUMBER.matcher(cause).replaceAll("#");
    cause = SPACE.matcher(cause.trim()).replaceAll(" ");
    return cause.length() > 500 ? cause.substring(0, 500) : cause;
  }

  /** The count after one more failure: same cause, one more; any other, a fresh 1. */
  static int next(int before, String beforeCause, String cause) {
    return cause.toLowerCase(Locale.ROOT).equals(lower(beforeCause)) ? before + 1 : 1;
  }

  /**
   * The slots after one more failure in {@code slot}: appended to those of the same cause, alone
   * otherwise, the oldest dropped past {@link #SLOTS_KEPT}.
   */
  static String slots(String before, boolean sameCause, Long slot) {
    List<String> kept = new ArrayList<>();
    if (sameCause && before != null && !before.isBlank()) {
      kept.addAll(Arrays.asList(before.split(",")));
    }
    kept.add(String.valueOf(slot));
    while (kept.size() > SLOTS_KEPT) {
      kept.remove(0);
    }
    return String.join(",", kept);
  }

  /** The slots as a reader is told them: {@code workspace 12, workspace 14}. */
  static String describeSlots(String slots) {
    if (slots == null || slots.isBlank()) {
      return "none recorded";
    }
    return String.join(
        ", ", Arrays.stream(slots.split(",")).map(s -> "workspace " + s.trim()).toList());
  }

  /**
   * What in a slot's runtime error says its volume is not worth starting over again (qits-3002): a
   * clone git itself calls corrupt, or the daemon's "not a usable checkout" for a {@code .git} a
   * cut-off clone left with no commit (qits-workspace-daemon's {@code Provisioner}).
   */
  private static final List<String> VOLUME_DISCARDING =
      List.of(
          "not a usable checkout",
          "could not align the existing checkout",
          "not a git repository",
          "corrupt",
          "bad object",
          "missing object",
          "unable to read",
          "invalid object",
          "bad config");

  /**
   * Whether a slot that failed with {@code runtimeError} has a volume to discard rather than keep
   * for its agent's next start (qits-3002): its git work reads as corrupt.
   */
  static boolean discardsVolume(String runtimeError) {
    if (runtimeError == null || runtimeError.isBlank()) {
      return false;
    }
    String error = runtimeError.toLowerCase(Locale.ROOT);
    return VOLUME_DISCARDING.stream().anyMatch(error::contains);
  }

  /** The slot a failure was last counted in: the last of {@code provision_failure_slots}, or null. */
  static Long lastSlot(String slots) {
    if (slots == null || slots.isBlank()) {
      return null;
    }
    String[] all = slots.split(",");
    try {
      return Long.valueOf(all[all.length - 1].trim());
    } catch (NumberFormatException unreadable) {
      return null;
    }
  }

  private static String lower(String value) {
    return value == null ? null : value.toLowerCase(Locale.ROOT);
  }
}
