package eu.wohlben.qits.maintenance.githostsync;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): which of the two git hosts.
 *
 * <p>{@code wire} is the word the store and the log lines use.
 */
public enum Side {
  JAVA("java"),
  GO("go");

  private final String wire;

  Side(String wire) {
    this.wire = wire;
  }

  public String wire() {
    return wire;
  }

  public Side other() {
    return this == JAVA ? GO : JAVA;
  }
}
