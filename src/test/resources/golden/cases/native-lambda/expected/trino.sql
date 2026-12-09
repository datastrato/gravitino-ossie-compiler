SELECT "b_orders"."amount"
FROM (SELECT DISTINCT "orders"."amount" AS "amount"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders"
        WHERE "any_match"("orders"."amounts", "x" -> "x" > 0)) AS "b_orders";
