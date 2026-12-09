SELECT "b_store_sales"."region", "c0" AS "total_sales"
FROM (SELECT "kr"."region" AS "region", SUM("store_sales"."sales_amount") AS "c0"
        FROM "sales"."stores"."store_sales" AS "store_sales"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "store_sales"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "region"
                FROM "sales"."stores"."customers" AS "customers") AS "kr" ON "store_sales"."customer_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."region") AS "b_store_sales";
