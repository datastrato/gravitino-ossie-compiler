SELECT "c0" AS "total_revenue"
FROM (SELECT SUM("orders"."amount") AS "c0"
        FROM "sales"."retail"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."customer_id" END AS "_lookup_key_0", "customers"."region" = 'EAST' AS "_lookup_filter", TRUE AS "_lookup_matched"
                FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "orders"."customer_id" = "kr"."_lookup_key_0"
        WHERE CASE WHEN "kr"."_lookup_matched" IS NULL THEN NULL = 'EAST' ELSE "kr"."_lookup_filter" END) AS "b_orders";
