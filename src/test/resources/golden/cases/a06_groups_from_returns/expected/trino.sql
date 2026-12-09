SELECT "b_returns"."region", "c0" AS "total_returns"
FROM (SELECT "kr"."region" AS "region", SUM("returns"."amount") AS "c0"
        FROM "sales"."retail"."returns" AS "returns"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "returns"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "region"
                FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "returns"."customer_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."region") AS "b_returns";
