SELECT CAST("c0" AS DOUBLE) / "c1" AS "revenue_per_customer"
FROM (SELECT SUM("orders"."amount") AS "c0"
        FROM "sales"."retail"."orders" AS "orders") AS "b_orders"
    CROSS JOIN (SELECT COUNT(DISTINCT "customers"."customer_id") AS "c1"
        FROM "sales"."retail"."customers" AS "customers") AS "b_customers";
