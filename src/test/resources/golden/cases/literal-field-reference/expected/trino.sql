SELECT "b_orders"."reference_text"
FROM (SELECT DISTINCT 'orders.amount' AS "reference_text"
        FROM (SELECT * FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts)) AS "orders"
        WHERE 'orders.' || 'amount' = 'orders.amount') AS "b_orders";
