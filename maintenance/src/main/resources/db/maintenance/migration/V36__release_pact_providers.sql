-- THE PACTS EACH RELEASE DECLARED, READ AT ITS OWN TAG (qits-3183).
--
-- `GET /deployed-pacts` used to pick, for every deployed consumer version, the newest published
-- `<consumer>-pacts-<provider>` jar at or below it. A pact jar is published only when it changes,
-- and a release that DROPS the pact publishes nothing, so the last jar stayed the floor of every
-- later release for good. Measured 2026-12-05: qits-githost-service listed against
-- qits-projects-service at 2026.1018.160706 for deployed 2026.1205.10107, whose release.yml names
-- no such pact.
--
-- One row per released (repository, version): the `contracts.pacts` keys of
-- `.config/qits/release.yml` at `refs/tags/<version>`. A tag never moves, so a row is written once
-- and never updated. `providers` is the sorted keys joined by newlines, empty when the release
-- declared none. No row means "not read yet" (or not readable): the version keeps its pact.
create table mt_release_pact_providers (
    id uuid not null,

    -- The repository that released, as `mt_repository.name` spells it.
    repository varchar(255) not null,

    -- The released version, which is also the tag's name.
    version varchar(255) not null,

    -- Every provider the release declared a pact against, sorted, newline-joined; '' for none.
    providers text not null,

    read_at timestamp with time zone not null,

    primary key (id)
);

create unique index uq_mt_release_pact_providers on mt_release_pact_providers (repository, version);
