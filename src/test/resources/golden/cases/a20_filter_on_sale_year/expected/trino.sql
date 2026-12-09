SELECT "c0" AS "total_sales"
FROM (SELECT SUM("store_sales"."sales_amount") AS "c0"
        FROM "sales"."stores"."store_sales" AS "store_sales"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "date_dim"."date_id" ELSE "store_sales"."sale_date_id" END AS "_lookup_key_0", "date_dim"."d_year" = 2024 AS "_lookup_filter", TRUE AS "_lookup_matched"
                FROM "sales"."stores"."date_dim" AS "date_dim") AS "kr" ON "store_sales"."sale_date_id" = "kr"."_lookup_key_0"
        WHERE CASE WHEN "kr"."_lookup_matched" IS NULL THEN NULL = 2024 ELSE "kr"."_lookup_filter" END) AS "b_store_sales";
