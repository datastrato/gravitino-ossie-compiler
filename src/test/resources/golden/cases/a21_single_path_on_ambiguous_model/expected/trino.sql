SELECT "b_store_returns"."year", "c0" AS "total_returns"
FROM (SELECT "kr"."year" AS "year", SUM("store_returns"."return_amount") AS "c0"
        FROM "sales"."stores"."store_returns" AS "store_returns"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "date_dim"."date_id" ELSE "store_returns"."return_date_id" END AS "_lookup_key_0", "date_dim"."d_year" AS "year"
                FROM "sales"."stores"."date_dim" AS "date_dim") AS "kr" ON "store_returns"."return_date_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."year") AS "b_store_returns";
