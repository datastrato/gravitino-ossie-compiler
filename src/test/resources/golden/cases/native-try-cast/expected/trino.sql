SELECT "b_orders"."invalid_cast"
FROM (SELECT DISTINCT TRY_CAST('invalid' AS INTEGER) AS "invalid_cast"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders") AS "b_orders";
