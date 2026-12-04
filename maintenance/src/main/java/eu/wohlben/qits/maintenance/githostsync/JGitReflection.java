package eu.wohlben.qits.maintenance.githostsync;

import io.quarkus.runtime.annotations.RegisterForReflection;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.diff.DiffAlgorithm;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.lib.BranchConfig;
import org.eclipse.jgit.lib.CommitConfig;
import org.eclipse.jgit.lib.CoreConfig;
import org.eclipse.jgit.lib.GpgConfig;
import org.eclipse.jgit.lib.SubmoduleConfig;
import org.eclipse.jgit.submodule.SubmoduleWalk;
import org.eclipse.jgit.transport.HttpConfig;
import org.eclipse.jgit.transport.PushConfig;
import org.eclipse.jgit.transport.TransferConfig;
import org.eclipse.jgit.util.sha1.SHA1;

/**
 * TEMPORARY (qits-3140, removed in qits-3158): the JGit enums its config reader reaches by
 * reflection, for the native image. The same list qits-githost-service registers.
 */
@RegisterForReflection(
    targets = {
      MergeCommand.FastForwardMode.Merge.class,
      DiffAlgorithm.SupportedAlgorithm.class,
      DirCache.DirCacheVersion.class,
      BranchConfig.BranchRebaseMode.class,
      CommitConfig.CleanupMode.class,
      CoreConfig.AutoCRLF.class,
      CoreConfig.CheckStat.class,
      CoreConfig.EOL.class,
      CoreConfig.HideDotFiles.class,
      CoreConfig.LogRefUpdates.class,
      CoreConfig.SymLinks.class,
      CoreConfig.TrustStat.class,
      GpgConfig.GpgFormat.class,
      SubmoduleConfig.FetchRecurseSubmodulesMode.class,
      SubmoduleWalk.IgnoreSubmoduleMode.class,
      HttpConfig.HttpRedirectMode.class,
      PushConfig.PushDefault.class,
      PushConfig.PushRecurseSubmodulesMode.class,
      TransferConfig.FsckMode.class,
      SHA1.Sha1Implementation.class
    })
final class JGitReflection {

  private JGitReflection() {}
}
