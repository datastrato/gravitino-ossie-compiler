SELECT "b_store_sales"."brand", "b_store_sales"."state", "c0" AS "total_sales"
FROM (SELECT "kr"."brand" AS "brand", "kr_"."state" AS "state", SUM("store_sales"."sales_amount") AS "c0"
        FROM "sales"."stores"."store_sales" AS "store_sales"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "item"."item_id" ELSE "store_sales"."item_id" END AS "_lookup_key_0", "item"."brand" AS "brand"
                FROM "sales"."stores"."item" AS "item") AS "kr" ON "store_sales"."item_id" = "kr"."_lookup_key_0"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "store"."store_id" ELSE "store_sales"."store_id" END AS "_lookup_key_0", "store"."state" AS "state"
                FROM "sales"."stores"."store" AS "store") AS "kr_" ON "store_sales"."store_id" = "kr_"."_lookup_key_0"
        GROUP BY "kr"."brand", "kr_"."state") AS "b_store_sales";
