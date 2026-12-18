-- Multi-screen synchronisation: screens in a group marked `sync` play in step with each other.
ALTER TABLE screen_groups ADD COLUMN sync boolean NOT NULL DEFAULT false;

-- How long a video lasts, read from the file the first time a synchronised group needs it
-- (NULL = not read yet, 0 = could not be read).
ALTER TABLE media ADD COLUMN duration_ms bigint;
