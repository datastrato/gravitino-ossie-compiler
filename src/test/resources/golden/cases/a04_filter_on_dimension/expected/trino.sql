SELECT "keys"."region", "c0" AS "total_revenue", "c1" AS "total_returns"
FROM (SELECT "branch_rows"."region", ANY_VALUE("branch_rows"."c0") AS "c0", ANY_VALUE("branch_rows"."c1") AS "c1"
        FROM (SELECT "b_orders"."region", "b_orders"."c0" AS "c0", NULL AS "c1", 0 AS "branch_id"
                    FROM (SELECT "kr"."region" AS "region", SUM("orders"."amount") AS "c0"
                            FROM "sales"."retail"."orders" AS "orders"
                                LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "region"
                                    FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "orders"."customer_id" = "kr"."_lookup_key_0"
                            WHERE "kr"."region" <> 'EAST'
                            GROUP BY "kr"."region") AS "b_orders"
                    UNION ALL
                    SELECT "b_returns"."region", NULL AS "c0", "b_returns"."c1" AS "c1", 1 AS "branch_id"
                    FROM (SELECT "kr"."region" AS "region", SUM("returns"."amount") AS "c1"
                            FROM "sales"."retail"."returns" AS "returns"
                                LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "returns"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "region"
                                    FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "returns"."customer_id" = "kr"."_lookup_key_0"
                            WHERE "kr"."region" <> 'EAST'
                            GROUP BY "kr"."region") AS "b_returns") AS "branch_rows"
        GROUP BY "branch_rows"."region") AS "keys";
