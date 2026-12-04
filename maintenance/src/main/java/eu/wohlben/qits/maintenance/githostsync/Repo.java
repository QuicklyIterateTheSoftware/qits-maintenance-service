package eu.wohlben.qits.maintenance.githostsync;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): one repository as the sync addresses it.
 *
 * @param id qits-projects' row id, which is also the git hosts' storage id: what the sync's state
 *     and its local mirror are keyed by. Never part of a url.
 * @param project the project's id (or slug), the first segment of the public clone url
 * @param name the repository's name, the second
 */
public record Repo(String id, String project, String name) {

  @Override
  public String toString() {
    return project + "/" + name;
  }
}
