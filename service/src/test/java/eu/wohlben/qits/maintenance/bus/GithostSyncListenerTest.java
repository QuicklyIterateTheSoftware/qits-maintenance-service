package eu.wohlben.qits.maintenance.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.maintenance.githostsync.GithostSyncQueue;
import eu.wohlben.qits.maintenance.githostsync.GithostSyncSettings;
import eu.wohlben.qits.maintenance.githostsync.Side;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** TEMPORARY (qits-3140, removed in qits-3158): the githost sync's ear, off the real bytes. */
class GithostSyncListenerTest {

  private static final String JAVA = "eu.wohlben.qits:qits-githost-service";

  private static final String GO = "qits-githost-go";

  private final List<String> queued = new ArrayList<>();

  private boolean enabled = true;

  private GithostSyncListener listener;

  @BeforeEach
  void setUp() {
    listener = new GithostSyncListener();
    listener.settings =
        new GithostSyncSettings() {
          @Override
          public boolean enabled() {
            return enabled;
          }

          @Override
          public Optional<Side> publishedBy(String publisher) {
            if (JAVA.equals(publisher)) {
              return Optional.of(Side.JAVA);
            }
            return GO.equals(publisher) ? Optional.of(Side.GO) : Optional.empty();
          }
        };
    listener.queue =
        new GithostSyncQueue() {
          @Override
          public void requestRef(String repoId, String ref) {
            queued.add(repoId + " " + ref);
          }
        };
  }

  @Test
  void aPushOfEitherHostQueuesItsRef() {
    listener.onFrame(
        frame(
            "SCMPublishCommit",
            ForeignEventContractTest.scmPublishCommitPayload("repo", "main", "abc"),
            JAVA));
    listener.onFrame(
        frame(
            "SCMDeleteBranch",
            ForeignEventContractTest.scmDeleteBranchPayload("repo", "feature"),
            GO));

    assertEquals(List.of("storage-1 refs/heads/main", "storage-1 refs/heads/feature"), queued);
  }

  @Test
  void nothingIsQueuedWhileTheGoGithostIsNotConfigured() {
    enabled = false;
    listener.onFrame(
        frame(
            "SCMPublishCommit",
            ForeignEventContractTest.scmPublishCommitPayload("repo", "main", "abc"),
            JAVA));
    assertEquals(List.of(), queued);
  }

  @Test
  void aFrameWithNoPublisherIsSettled() {
    listener.onFrame(
        frame(
            "SCMPublishCommit",
            ForeignEventContractTest.scmPublishCommitPayload("repo", "main", "abc"),
            null));
    assertEquals(List.of(), queued);
  }

  /** Only the two configured publishers: "not Java" is not "Go". */
  @Test
  void aFrameFromAnyOtherPublisherIsDropped() {
    listener.onFrame(
        frame(
            "SCMDeleteBranch",
            ForeignEventContractTest.scmDeleteBranchPayload("repo", "feature"),
            "eu.wohlben.qits:qits-projects-service"));
    assertEquals(List.of(), queued);
  }

  @Test
  void aTagEventNamesATagRef() {
    assertEquals(
        "refs/tags/v1",
        GithostSyncListener.ref(
            "SCMDeleteTag", new GithostSyncListener.GithostPushPayload("r", null, "v1")));
  }

  private static EventFrame frame(String name, String payload, String publisher) {
    return new EventFrame(
        "e-1", name, Instant.parse("2026-12-04T10:00:00Z"), payload, null, null, "dev", publisher);
  }
}
