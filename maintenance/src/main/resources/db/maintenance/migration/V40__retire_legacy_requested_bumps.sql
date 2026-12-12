-- Retire legacy pre-cutover mt_bump rows stuck in REQUESTED (qits-3828).
-- qits-3382 removed qits-ci and the maintenance automation dispatcher, so rows
-- left in REQUESTED before cutover can never advance, yet BumpDispatcher still
-- subtracts every REQUESTED row from free release room. Mark them FAILED so
-- they stop starving maintenance bumps.
UPDATE mt_bump
SET status = 'FAILED',
    finished_at = COALESCE(finished_at, now()),
    message = 'retired: legacy pre-cutover CI request (qits-3828)'
WHERE status = 'REQUESTED'
  AND ci_run_id IS NULL;
