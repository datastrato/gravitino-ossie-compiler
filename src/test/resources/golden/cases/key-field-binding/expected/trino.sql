SELECT "b_orders"."region", "c0" AS "total_revenue"
FROM (SELECT "kr"."region" AS "region", SUM("orders"."order_total") AS "c0"
        FROM "sales"."binding"."2024_orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_key" ELSE "orders"."customer_ref" END AS "_lookup_key_0", "customers"."region" AS "region"
                FROM "sales"."binding"."customer-items" AS "customers") AS "kr" ON "orders"."customer_ref" = "kr"."_lookup_key_0"
        WHERE "orders"."order_total" > 100
        GROUP BY "kr"."region") AS "b_orders"
ORDER BY "region" NULLS LAST
OFFSET 1 ROWS;
