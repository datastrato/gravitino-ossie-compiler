SELECT "b_orders"."region_name", "c0" AS "total_revenue"
FROM (SELECT "kr"."region_name" AS "region_name", SUM("orders"."amount") AS "c0"
        FROM "sales"."legacy"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "regions"."region_id" ELSE "orders"."region_id" END AS "_lookup_key_0", "regions"."region_name" AS "region_name"
                FROM "sales"."legacy"."regions" AS "regions") AS "kr" ON "orders"."region_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."region_name") AS "b_orders";
