-- Where a screen sits within its group, for a video wall (arbitrary units: 1 = one screen's width).
-- All four are set together or not at all.
ALTER TABLE screen_group_members
  ADD COLUMN x double precision,
  ADD COLUMN y double precision,
  ADD COLUMN w double precision,
  ADD COLUMN h double precision,
  ADD CONSTRAINT screen_group_members_placed CHECK (
    (x IS NULL AND y IS NULL AND w IS NULL AND h IS NULL)
    OR (x IS NOT NULL AND y IS NOT NULL AND w IS NOT NULL AND h IS NOT NULL AND w > 0 AND h > 0)
  );
