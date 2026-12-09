SELECT label, seen_at FROM (VALUES
  ('first', TIMESTAMP '2024-01-01 00:30:00.000 UTC'),
  ('second', TIMESTAMP '2023-12-31 16:30:00.000 America/Los_Angeles'),
  ('later', TIMESTAMP '2024-01-01 01:00:00.000123 UTC'),
  ('fall_early', at_timezone(TIMESTAMP '2024-11-03 08:30:00.000 UTC', 'America/Los_Angeles')),
  ('fall_late', at_timezone(TIMESTAMP '2024-11-03 09:30:00.000 UTC', 'America/Los_Angeles')))
  AS v(label, seen_at)
ORDER BY seen_at, label DESC;
