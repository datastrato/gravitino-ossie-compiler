SELECT "b_store_sales"."year", "c0" AS "total_sales"
FROM (SELECT "kr"."year" AS "year", SUM("store_sales"."sales_amount") AS "c0"
        FROM "sales"."stores"."store_sales" AS "store_sales"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "date_dim"."date_id" ELSE "store_sales"."sale_date_id" END AS "_lookup_key_0", "date_dim"."d_year" AS "year"
                FROM "sales"."stores"."date_dim" AS "date_dim") AS "kr" ON "store_sales"."sale_date_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."year") AS "b_store_sales";
