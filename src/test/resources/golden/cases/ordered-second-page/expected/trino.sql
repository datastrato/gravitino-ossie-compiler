SELECT "b_orders"."region", "c0" AS "revenue"
FROM (SELECT "kr"."region" AS "region", SUM("orders"."amount") AS "c0"
        FROM "sales"."mart"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."o_custkey" END AS "_lookup_key_0", "customers"."region" AS "region"
                FROM "sales"."mart"."customers" AS "customers") AS "kr" ON "orders"."o_custkey" = "kr"."_lookup_key_0"
        WHERE "orders"."amount" >= 100
        GROUP BY "kr"."region") AS "b_orders"
ORDER BY "revenue" DESC NULLS FIRST, "region" NULLS LAST
OFFSET 1 ROWS
LIMIT 1;
