package eu.wohlben.qits.maintenance.model;

import java.util.Optional;

/**
 * Whether a string is a Go module path, by Go's own rules ({@code golang.org/x/mod/module
 * CheckPath}).
 *
 * <p><b>A module name comes from a go.mod, which a repository controls</b>, and it becomes part of a
 * request path to the GOPROXY. So it is checked before it can be called internal and before any
 * lookup: a name that fails here is neither (qits-3115).
 *
 * <ul>
 *   <li>Only {@code A-Z a-z 0-9 . - _ ~} and the slash between elements.
 *   <li>No leading or trailing slash, and no empty, {@code .} or {@code ..} element.
 *   <li>No element starts or ends with a dot.
 *   <li>The first element holds a dot, is lower case, and does not start with a dash.
 * </ul>
 */
public final class GoModulePath {

  /** How many characters of a name {@link #printable} keeps before it cuts. */
  static final int MAX_PRINTED = 200;

  private GoModulePath() {}

  /**
   * A name from a repository, safe to put in a log line or an error column: every character outside
   * printable ASCII (control characters, CR, LF, ESC, anything non-ASCII) becomes {@code ?}, and a
   * name longer than {@value #MAX_PRINTED} characters is cut and ends in {@code ...}. A repository
   * then cannot forge a log line or colour a terminal through a go.mod.
   */
  public static String printable(String name) {
    if (name == null) {
      return "null";
    }
    boolean cut = name.length() > MAX_PRINTED;
    String kept = cut ? name.substring(0, MAX_PRINTED) : name;
    StringBuilder out = new StringBuilder(kept.length() + 3);
    for (int i = 0; i < kept.length(); i++) {
      char c = kept.charAt(i);
      out.append(c >= 0x20 && c <= 0x7e ? c : '?');
    }
    return cut ? out.append("...").toString() : out.toString();
  }

  /** Whether {@code path} is a valid Go module path. */
  public static boolean valid(String path) {
    return problem(path).isEmpty();
  }

  /** Why {@code path} is not a valid Go module path, or empty when it is. */
  public static Optional<String> problem(String path) {
    if (path == null || path.isEmpty()) {
      return Optional.of("the path is empty");
    }
    if (path.startsWith("/") || path.endsWith("/")) {
      return Optional.of("the path starts or ends with a slash");
    }
    String[] elements = path.split("/", -1);
    for (String element : elements) {
      if (element.isEmpty()) {
        return Optional.of("the path has an empty element");
      }
      if (element.equals(".") || element.equals("..")) {
        return Optional.of("the path has a '" + printable(element) + "' element");
      }
      if (element.startsWith(".") || element.endsWith(".")) {
        return Optional.of("the element '" + printable(element) + "' starts or ends with a dot");
      }
      for (int i = 0; i < element.length(); i++) {
        char c = element.charAt(i);
        boolean allowed =
            (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '.'
                || c == '-'
                || c == '_'
                || c == '~';
        if (!allowed) {
          return Optional.of("the path holds a character Go does not allow in a module path");
        }
      }
    }
    String first = elements[0];
    if (first.indexOf('.') < 0) {
      return Optional.of("the first element '" + printable(first) + "' holds no dot");
    }
    if (first.startsWith("-")) {
      return Optional.of("the first element starts with a dash");
    }
    for (int i = 0; i < first.length(); i++) {
      char c = first.charAt(i);
      if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-')) {
        return Optional.of("the first element may hold only lower-case letters, digits, dots and dashes");
      }
    }
    return Optional.empty();
  }
}
