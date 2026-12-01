-- WHAT A BUMP COMMIT MOVED, AND WHERE EACH MOVE CAME FROM (qits-2994, epic qits-2913).
--
-- A bump commit's subject names the tickets its upgrade brings in, and nothing names them per pin:
-- `qits changelog bump-message` joins the changelogs of every release a pin skipped over and keeps
-- only the union. This table keeps the parts, written in the same pass that proves the changelogs
-- (`AutomationService.changelogs`), one row per change the bump sends:
--
--   * the pin itself — ecosystem, manifest path (a gitlink's path for a gitlink), name, from, to;
--   * upstream_repository — the repository whose releases the range walks, from the changelog
--     range. Null on a change with no range: an EXTERNAL pin, or an internal one whose repository
--     predates changelogs;
--   * versions — the range, oldest first in calver order, as JSON text (the convention of every
--     other JSON column here): `[{"version","releaseRequestQualifiedId","tickets":[],"ticketsRead"}]`.
--     The release request is the docs listing's `release.request.qualified-id`; the tickets are the
--     last line of that version's CHANGELOG.md, the same line the CLI reads for the subject.
--     `ticketsRead` false says the document could not be read — provenance never holds a bump.
--
-- A retried dispatch replaces a bump's rows whole. The rows go with their bump.
create table mt_bump_dependency (
    id uuid primary key,
    bump_id uuid not null references mt_bump(id) on delete cascade,
    position integer not null,
    ecosystem varchar(32) not null,
    manifest_path varchar(512) not null,
    name varchar(512) not null,
    from_version varchar(255),
    to_version varchar(255) not null,
    upstream_repository varchar(255),
    versions text not null default '[]',
    unique (bump_id, position)
);

create index mt_bump_dependency_bump on mt_bump_dependency (bump_id);

-- `GET /dependency-changes?sha=` reads bumps by the commit they pushed.
create index mt_bump_result_sha on mt_bump (result_sha);
