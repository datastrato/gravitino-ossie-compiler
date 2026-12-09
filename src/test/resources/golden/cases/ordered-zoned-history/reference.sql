WITH readings(instant) AS (
  VALUES (at_timezone(TIMESTAMP '2024-11-03 09:30:00.000 UTC', 'America/Los_Angeles')),
         (at_timezone(TIMESTAMP '2024-11-03 08:30:00.000 UTC', 'America/Los_Angeles'))
)
SELECT instant,
       MAP(ARRAY['clock'], ARRAY[ARRAY[CAST(ROW(instant) AS ROW(seen TIMESTAMP(3) WITH TIME ZONE))]]) AS history,
       MAP(ARRAY[at_timezone(TIMESTAMP '2024-11-03 09:30:00.000 UTC', 'America/Los_Angeles'),
                 at_timezone(TIMESTAMP '2024-11-03 08:30:00.000 UTC', 'America/Los_Angeles')],
           ARRAY['late', 'early']) AS labels
FROM readings
ORDER BY instant;
