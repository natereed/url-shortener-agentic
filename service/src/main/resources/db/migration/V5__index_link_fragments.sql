-- Serves the duplicate check, which compares the fragment as well as the hash of the rest of
-- the URL. The fragment is read from the URL, so links created by version 1.0 need no change.
-- The expression must stay the same as in LinkRepository. links_dedupe_idx stays for 1.0.
-- The id gives the order the check asks for. Without it, PostgreSQL may read links in order of
-- their primary key instead of using this index.
CREATE INDEX links_dedupe_fragment_idx ON links (
    api_key_id,
    normalized_url_hash,
    ((CASE WHEN strpos(url, '#') > 0 THEN substr(url, strpos(url, '#')) ELSE '' END) COLLATE "C"),
    id
) WHERE NOT custom_alias AND deleted_at IS NULL;
