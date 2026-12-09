SELECT "b_orders"."region", "c0" AS "total_revenue"
FROM (SELECT "kr"."region" AS "region", SUM("orders"."amount") AS "c0"
        FROM "sales"."retail"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "region"
                FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "orders"."customer_id" = "kr"."_lookup_key_0"
        WHERE "orders"."amount" > 100
        GROUP BY "kr"."region") AS "b_orders";
