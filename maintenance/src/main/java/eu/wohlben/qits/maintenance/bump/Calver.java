package eu.wohlben.qits.maintenance.bump;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The order of the platform's release versions, {@code YYYY.MMDD.HHMMSS}.
 *
 * <p><b>Every dot segment is a NUMBER, and a string compare gets the estate's own versions
 * wrong.</b> The segments are not zero-padded — a release cut at 06:18:54 is {@code
 * 2026.1007.61854} — so {@code 2026.1007.171656} sorts before it as text and after it as the clock
 * says. The same holds across months: {@code 2026.1006.x} is newer than {@code 2026.919.x}. This is
 * the ordering qits-githost's pin rule uses for the same strings (component by component as
 * numbers, the shorter padded with zeros), so the two services agree about which tag is newest.
 *
 * <p>A version that is not all digits and dots is not one the platform cut. It is ordered BELOW
 * every calver rather than guessed at, and among such strings by their text, so the comparison
 * stays total and a stray value can never be chosen over a real release.
 */
public final class Calver {

  /** Oldest first. */
  public static final Comparator<String> ORDER = Calver::compare;

  /**
   * A release version as this platform cuts it: year, month and day, time. Each part unpadded, the
   * month-and-day part from one to four digits.
   */
  private static final Pattern RELEASE = Pattern.compile("([0-9]{4})\\.([0-9]{1,4})\\.([0-9]+)");

  /** The Go spelling of a release: {@code v0.<YYYYMMDD>.<time>}, the time without leading zeros. */
  private static final Pattern GO_RELEASE =
      Pattern.compile("v0\\.([0-9]{4})([0-9]{2})([0-9]{2})\\.(0|[1-9][0-9]*)");

  private Calver() {}

  /**
   * The Go module version of a release (owner ruling, epic qits-3101): {@code 2026.1204.81632}
   * becomes {@code v0.20261204.81632}.
   *
   * <p>Month and day are padded to four digits INSIDE the one date number, so the date orders as a
   * number. The time stays unpadded: semver forbids a leading zero, so {@code v0.20261204.081632}
   * is not a version. Empty for a string that is not a release this platform cut.
   */
  public static Optional<String> toGo(String version) {
    if (version == null) {
      return Optional.empty();
    }
    Matcher matcher = RELEASE.matcher(version.trim());
    if (!matcher.matches()) {
      return Optional.empty();
    }
    int monthDay = Integer.parseInt(matcher.group(2));
    int month = monthDay / 100;
    int day = monthDay % 100;
    if (month < 1 || month > 12 || day < 1 || day > 31) {
      return Optional.empty();
    }
    String time = new BigInteger(matcher.group(3)).toString();
    return Optional.of(
        "v0." + matcher.group(1) + String.format("%02d%02d", month, day) + "." + time);
  }

  /**
   * The release a Go module version names: {@code v0.20261204.81632} becomes {@code
   * 2026.1204.81632}, and {@code v0.20260919.40352} becomes {@code 2026.919.40352}. Empty for any
   * other Go version, a third-party one included.
   */
  public static Optional<String> fromGo(String version) {
    if (version == null) {
      return Optional.empty();
    }
    Matcher matcher = GO_RELEASE.matcher(version.trim());
    if (!matcher.matches()) {
      return Optional.empty();
    }
    int month = Integer.parseInt(matcher.group(2));
    int day = Integer.parseInt(matcher.group(3));
    if (month < 1 || month > 12 || day < 1 || day > 31) {
      return Optional.empty();
    }
    return Optional.of(matcher.group(1) + "." + (month * 100 + day) + "." + matcher.group(4));
  }

  /** Whether the string is a run of dot-separated digit groups. */
  public static boolean isCalver(String version) {
    return version != null && version.matches("[0-9]+(?:\\.[0-9]+)*");
  }

  /** Negative when {@code a} is older than {@code b}, positive when newer, zero when equal. */
  public static int compare(String a, String b) {
    boolean calverA = isCalver(a);
    boolean calverB = isCalver(b);
    if (!calverA || !calverB) {
      if (calverA != calverB) {
        return calverA ? 1 : -1;
      }
      return String.valueOf(a).compareTo(String.valueOf(b));
    }
    String[] left = a.split("\\.");
    String[] right = b.split("\\.");
    for (int index = 0; index < Math.max(left.length, right.length); index++) {
      BigInteger l = index < left.length ? new BigInteger(left[index]) : BigInteger.ZERO;
      BigInteger r = index < right.length ? new BigInteger(right[index]) : BigInteger.ZERO;
      int compared = l.compareTo(r);
      if (compared != 0) {
        return compared;
      }
    }
    return 0;
  }
}
