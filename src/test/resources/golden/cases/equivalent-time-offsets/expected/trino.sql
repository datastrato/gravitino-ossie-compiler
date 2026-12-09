SELECT "b_events"."clock"
FROM (SELECT DISTINCT "events"."clock" AS "clock"
        FROM (SELECT * FROM (VALUES (TIME '10:00:00.000000000123 +00:00'),
                     (TIME '12:00:00.000000000123 +02:00'),
                     (TIME '01:00:00.000000000123 +02:00')) AS v(clock)) AS "events") AS "b_events"
ORDER BY "clock" NULLS LAST;
