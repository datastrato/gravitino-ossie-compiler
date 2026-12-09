SELECT "b_events"."instant", "b_events"."history", "b_events"."labels"
FROM (SELECT DISTINCT "events"."instant" AS "instant", "events"."history" AS "history", "events"."labels" AS "labels"
        FROM (SELECT instant,
  MAP(ARRAY['clock'], ARRAY[ARRAY[CAST(ROW(instant) AS ROW(seen TIMESTAMP(3) WITH TIME ZONE))]]) AS history,
  MAP(ARRAY[at_timezone(TIMESTAMP '2024-11-03 08:30:00.000 UTC', 'America/Los_Angeles'),
            at_timezone(TIMESTAMP '2024-11-03 09:30:00.000 UTC', 'America/Los_Angeles')],
      ARRAY['early', 'late']) AS labels
FROM (SELECT at_timezone(utc_time, 'America/Los_Angeles') AS instant
      FROM (VALUES (TIMESTAMP '2024-11-03 08:30:00.000 UTC'),
                   (TIMESTAMP '2024-11-03 09:30:00.000 UTC')) AS readings(utc_time)) AS events) AS "events") AS "b_events"
ORDER BY "instant" NULLS LAST;
