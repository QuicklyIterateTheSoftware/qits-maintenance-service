-- The githost sync (V35, qits-3140) is gone (qits-3158): the Go githost is the only githost. Its two
-- tables go with it.
drop table if exists mt_githost_sync_conflict;
drop table if exists mt_githost_sync_ref;
