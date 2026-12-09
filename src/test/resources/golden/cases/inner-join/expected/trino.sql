SELECT "b_orders"."name", "c0" AS "total_revenue"
FROM (SELECT "kr"."name" AS "name", SUM("orders"."amount") AS "c0"
        FROM "sales"."legacy"."orders" AS "orders"
            INNER JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."customer_id" END AS "_lookup_key_0", "customers"."name" AS "name"
                FROM "sales"."legacy"."customers" AS "customers") AS "kr" ON "orders"."customer_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."name") AS "b_orders";
