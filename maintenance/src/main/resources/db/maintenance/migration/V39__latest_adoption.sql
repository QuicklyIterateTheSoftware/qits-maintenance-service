-- THE LATEST ADOPTION ANSWER, KEPT ACROSS RESTARTS (qits-3653).
--
-- `GET /adoption/latest` walks the whole estate's release history, which takes seconds. The
-- service holds each answer and recomputes it after a write to what it reads; this table keeps the
-- held answers, so the first read after a deploy or a restart is served at once from the last
-- answer while the next refresh recomputes it.
--
-- One row per project the answer was asked for; '' is the answer for every project. Overwritten on
-- each recompute.
create table mt_latest_adoption (
    -- `mt_repository.project`, or '' for every project.
    project varchar(255) not null,

    -- `LatestAdoptionDto`, serialized.
    answer text not null,

    computed_at timestamp with time zone not null,

    primary key (project)
);
