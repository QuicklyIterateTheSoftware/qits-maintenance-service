-- GO SBOMS ARE READ NOW (qits-3216), so the go rows written FAILED because they could not be are
-- re-queued.
--
-- Since qits-3180 every `go` SoftwareRelease leaves an mt_artifact row (module path, release
-- calver), and qits-ci publishes a CycloneDX document for it at
-- `/artifacts/sboms/go/<declared name>/-/<calver>` (qits-3197). SbomClient.TYPES did not hold `go`,
-- so SbomIngestService wrote each of those rows FAILED without asking qits-artifacts. It does now.
--
-- ONLY the rows that rule wrote are moved: ecosystem `go` AND the ingest's own sentence for an
-- unaddressable type, or the client's. A go row FAILED for any other reason is a real reading of a
-- peer and is left as it is, and so is every other ecosystem.
--
-- PENDING is the outbox state, and nothing further is needed to drain it: RestartRecovery re-queues
-- every PENDING row at boot (this migration runs in the same boot, before it), and the hourly
-- SbomSweepSchedule is the belt behind that.
update mt_artifact
   set sbom_status = 'PENDING',
       sbom_error  = null
 where ecosystem = 'go'
   and sbom_status = 'FAILED'
   and (sbom_error = '''go'' is not an ecosystem this build can address'
        or sbom_error = '''go'' is not an artifact type the sbom route keys');
