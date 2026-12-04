package eu.wohlben.qits.maintenance.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.maintenance.githostsync.GithostSyncQueue;
import eu.wohlben.qits.maintenance.githostsync.GithostSyncSettings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** TEMPORARY (qits-3140, removed in qits-3158): the githost sync's ear, off the real bytes. */
class GithostSyncListenerTest {

  private static final String JAVA = "eu.wohlben.qits:qits-githost-service";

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
          public String javaPublisher() {
            return JAVA;
          }
        };
    listener.queue =
        new GithostSyncQueue() {
          @Override
          public void requestRef(String repoId, String ref, String hint) {
            queued.add(repoId + " " + ref + " " + hint);
          }
        };
  }

  @Test
  void aPushOfEitherHostQueuesItsRefWithTheValueBefore() {
    listener.onFrame(
        frame(
            "SCMPublishCommit",
            ForeignEventContractTest.scmPublishCommitPayload("repo", "main", "abc"),
            JAVA));
    listener.onFrame(
        frame(
            "SCMDeleteBranch",
            ForeignEventContractTest.scmDeleteBranchPayload("repo", "feature"),
            "qits-githost-go"));

    assertEquals(
        List.of(
            "storage-1 refs/heads/main 0000000", "storage-1 refs/heads/feature deadbeef"),
        queued);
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

  @Test
  void aTagEventNamesATagRef() {
    assertEquals(
        "refs/tags/v1",
        GithostSyncListener.ref(
            "SCMDeleteTag", new GithostSyncListener.GithostPushPayload("r", null, "v1", null, "a")));
  }

  private static EventFrame frame(String name, String payload, String publisher) {
    return new EventFrame(
        "e-1", name, Instant.parse("2026-12-04T10:00:00Z"), payload, null, null, "dev", publisher);
  }
}
