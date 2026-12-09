SELECT "b_orders"."area", "c0" AS "revenue"
FROM (SELECT "kr"."area" AS "area", SUM("orders"."amount") AS "c0"
        FROM "sales"."retail"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "area"
                FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "orders"."customer_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."area") AS "b_orders";
