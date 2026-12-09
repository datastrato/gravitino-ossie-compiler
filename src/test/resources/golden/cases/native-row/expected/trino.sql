SELECT "b_orders"."row_value"
FROM (SELECT DISTINCT ROW(1, 'a') AS "row_value"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders") AS "b_orders";
