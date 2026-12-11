package eu.wohlben.qits.maintenance.api;

import eu.wohlben.qits.maintenance.automation.SettleGate;
import eu.wohlben.qits.maintenance.entity.MtArtifact;
import eu.wohlben.qits.maintenance.entity.MtArtifactComponent;
import eu.wohlben.qits.maintenance.entity.MtArtifactEdge;
import eu.wohlben.qits.maintenance.entity.MtAutomationDeferral;
import eu.wohlben.qits.maintenance.entity.MtBranch;
import eu.wohlben.qits.maintenance.entity.MtBump;
import eu.wohlben.qits.maintenance.entity.MtBumpDependency;
import eu.wohlben.qits.maintenance.entity.MtGitlinkPin;
import eu.wohlben.qits.maintenance.entity.MtGitlinkTree;
import eu.wohlben.qits.maintenance.entity.MtGroup;
import eu.wohlben.qits.maintenance.entity.MtFinalizedRelease;
import eu.wohlben.qits.maintenance.entity.MtLatest;
import eu.wohlben.qits.maintenance.entity.MtPublishedArtifact;
import eu.wohlben.qits.maintenance.entity.MtMainPin;
import eu.wohlben.qits.maintenance.entity.MtPactEdge;
import eu.wohlben.qits.maintenance.entity.MtReleasePactProviders;
import eu.wohlben.qits.maintenance.entity.MtPin;
import eu.wohlben.qits.maintenance.entity.MtRelease;
import eu.wohlben.qits.maintenance.entity.MtReleasePin;
import eu.wohlben.qits.maintenance.entity.MtReleaseRequest;
import eu.wohlben.qits.maintenance.entity.MtRepository;
import eu.wohlben.qits.maintenance.entity.MtLatestAdoption;
import eu.wohlben.qits.maintenance.entity.MtSbomCheckRun;
import eu.wohlben.qits.maintenance.entity.MtSbomTicket;
import eu.wohlben.qits.maintenance.entity.MtSbomTicketVersion;
import eu.wohlben.qits.maintenance.entity.MtScan;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Duration;

/**
 * Empties the store between test methods.
 *
 * <p><b>The suite shares one database across a class</b> — Flyway's {@code clean-at-start} runs per
 * Quarkus start, not per test — and the bump rows are exactly the kind that must not leak: an
 * active bump holds its (repository, group) lock, so the second test of a class would be answered
 * 409 by the first test's row and read as a broken refusal rather than a dirty fixture.
 *
 * <p>A write the previous test's worker thread makes after this ran is a no-op: every store write
 * looks its row up first and returns when it is gone.
 */
@ApplicationScoped
public class InventoryReset {

  @Inject SettleGate settles;

  /**
   * The settle gate's memory first (qits-1892), then the store. A settle still in flight from the
   * previous test is waited out — it would write its rows after the delete — and every answer the
   * gate keeps is forgotten: it is keyed by request id alone, and every automation suite and the
   * provider states use the same request and fold, so a kept answer from one class was served as
   * the next class's trigger answer instead of the rows that class had just seeded.
   */
  public void clear() {
    settles.awaitQuiet(Duration.ofSeconds(30));
    QuarkusTransaction.joiningExisting().run(this::deleteAll);
  }

  private void deleteAll() {
    // The graph first: mt_artifact_component and mt_artifact_edge are the only rows in this schema
    // with a real foreign key, and it points at mt_artifact. (The release trains' node table held
    // the other one; V8 dropped both of their tables when the feature was retired.)
    // The SBOM check's tables first: versions point at their ticket row, the only other foreign key.
    MtSbomTicketVersion.deleteAll();
    MtSbomTicket.deleteAll();
    MtSbomCheckRun.deleteAll();
    MtLatestAdoption.deleteAll();
    MtArtifactEdge.deleteAll();
    MtArtifactComponent.deleteAll();
    MtArtifact.deleteAll();
    MtAutomationDeferral.deleteAll();
    // What a bump moved (V34) points at its bump; the cascade would take it, but say so.
    MtBumpDependency.deleteAll();
    MtBump.deleteAll();
    // What this service remembers about release requests (V21): who opened one, its upstream
    // restarts. A leftover "opened by maintenance" would plan external upgrades in the next test.
    MtReleaseRequest.deleteAll();
    MtBranch.deleteAll();
    MtScan.deleteAll();
    // The ledger, pins first: mt_release_pin.release_id is a plain uuid rather than a foreign key
    // (see V9), so nothing enforces the order — but writing it the other way round would leave the
    // pair looking like two unrelated tables to whoever reads this next.
    MtReleasePin.deleteAll();
    MtRelease.deleteAll();
    MtPin.deleteAll();
    MtGitlinkPin.deleteAll();
    MtMainPin.deleteAll();
    MtGitlinkTree.deleteAll();
    MtGroup.deleteAll();
    // The declared pact edges (V31, qits-1952): a leftover edge would pend an adoption in the next
    // test's provider.
    MtPactEdge.deleteAll();
    MtReleasePactProviders.deleteAll();
    MtLatest.deleteAll();
    // The finalization join (V27, qits-1472). A leftover finalized row would adopt the next
    // test's announcement on the spot.
    MtPublishedArtifact.deleteAll();
    MtFinalizedRelease.deleteAll();
    MtRepository.deleteAll();
  }

  /**
   * Drops only the latest-version rows, leaving the pins and the groups standing.
   *
   * <p>What that produces is a repository with an inventory and NOTHING PENDING — every pin is at the
   * newest version this service knows of, because it knows of none. It is the one state a fixture
   * cannot reach by scripting a registry differently: "no answer" and "the answer is the pinned
   * version" are two different rows and only this makes the second.
   */
  @Transactional
  public void clearLatest() {
    MtLatest.deleteAll();
  }
}
