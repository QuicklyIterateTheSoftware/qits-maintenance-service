package eu.wohlben.qits.maintenance.githostsync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** TEMPORARY (qits-3140, removed in qits-3158): the V35 tables through {@link GithostSyncStore}. */
@QuarkusTest
class GithostSyncStoreTest {

  @Inject GithostSyncStore store;

  @Test
  void theBaseIsWrittenRewrittenAndForgotten() {
    String repo = UUID.randomUUID().toString();
    store.agreed(repo, "refs/heads/main", "a".repeat(40));
    store.agreed(repo, "refs/heads/main", "b".repeat(40));
    assertEquals(Optional.of("b".repeat(40)), store.base(repo, "refs/heads/main"));

    store.agreed(repo, "refs/heads/main", null);
    assertEquals(Optional.empty(), store.base(repo, "refs/heads/main"));
  }

  @Test
  void aConflictIsKeptUntilTheHostsAgree() {
    String repo = UUID.randomUUID().toString();
    store.conflicted(repo, "refs/tags/v1", "a".repeat(40), null, "a reason", "qits-1");
    assertEquals(
        Optional.of(new SyncState.Conflict("a".repeat(40), null)),
        store.conflict(repo, "refs/tags/v1"));

    store.agreed(repo, "refs/tags/v1", "a".repeat(40));
    assertEquals(Optional.empty(), store.conflict(repo, "refs/tags/v1"));
  }
}
