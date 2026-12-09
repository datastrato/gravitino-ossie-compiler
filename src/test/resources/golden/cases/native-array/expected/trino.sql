SELECT "b_orders"."value_array"
FROM (SELECT DISTINCT ARRAY["orders"."amount", "orders"."x"] AS "value_array"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders") AS "b_orders";
