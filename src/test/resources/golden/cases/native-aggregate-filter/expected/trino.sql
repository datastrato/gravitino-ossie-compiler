SELECT "c0" AS "filtered"
FROM (SELECT SUM("orders"."amount") FILTER (WHERE "orders"."amount" > 0) AS "c0"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders") AS "b_orders";
