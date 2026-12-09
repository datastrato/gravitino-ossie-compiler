SELECT "c0" AS "total_revenue"
FROM (SELECT SUM("orders"."amount") AS "c0"
        FROM "sales"."legacy"."orders" AS "orders") AS "b_orders"
OFFSET 5 ROWS
LIMIT 0;
