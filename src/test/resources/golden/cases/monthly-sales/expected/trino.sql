SELECT "b_orders"."order_month", "c0" AS "total_revenue"
FROM (SELECT DATE_TRUNC('month', "orders"."order_date") AS "order_month", SUM("orders"."amount") AS "c0"
        FROM "sales"."legacy"."orders" AS "orders"
        WHERE "orders"."order_status" = 'COMPLETE'
        GROUP BY DATE_TRUNC('month', "orders"."order_date")) AS "b_orders"
ORDER BY "order_month" NULLS LAST;
