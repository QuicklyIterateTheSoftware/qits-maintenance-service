-- TEMPORARY (qits-3140): the githost sync's memory. Dropped again with the sync task in qits-3158.
--
-- mt_githost_sync_ref: the value a ref last had on BOTH git hosts at once, the sync's merge base.
-- A ref that differs is decided against it: the side still at the base did not move, so the other
-- side's change is copied over. No row means "never seen equal", and then only a fast-forward or a
-- ref missing on one side is copied.
--
-- mt_githost_sync_conflict: a ref the sync would not copy (a non-fast-forward, a moved tag, a
-- refused delete), at the two values it found. The issue is filed once per such state, and the
-- sync leaves the ref alone until either value changes. The row goes when the two hosts agree.
create table mt_githost_sync_ref (
    repo_id varchar(255) not null,
    ref varchar(1024) not null,
    sha varchar(64) not null,
    synced_at timestamp with time zone not null,
    primary key (repo_id, ref)
);

create table mt_githost_sync_conflict (
    repo_id varchar(255) not null,
    ref varchar(1024) not null,
    java_sha varchar(64),
    go_sha varchar(64),
    reason varchar(1024) not null,
    ticket varchar(255),
    reported_at timestamp with time zone not null,
    primary key (repo_id, ref)
);
