SELECT "b_orders"."local_date"
FROM (SELECT DISTINCT CAST(TIMESTAMP '2024-01-01 23:30:00 America/New_York' AT TIME ZONE 'UTC' AS DATE) AS "local_date"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders") AS "b_orders";
