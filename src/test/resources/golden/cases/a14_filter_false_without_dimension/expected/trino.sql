SELECT "c0" AS "total_revenue"
FROM (SELECT SUM("orders"."amount") AS "c0"
        FROM "sales"."retail"."orders" AS "orders"
        WHERE FALSE) AS "b_orders";
