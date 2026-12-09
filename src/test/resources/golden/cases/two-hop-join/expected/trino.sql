SELECT "b_returns"."name", "c0" AS "returned_amount"
FROM (SELECT "kr"."name" AS "name", SUM("returns"."amount") AS "c0"
        FROM "sales"."legacy"."returns" AS "returns"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "orders"."order_id" ELSE "returns"."order_id" END AS "_lookup_key_0", "customers"."name" AS "name"
                FROM "sales"."legacy"."orders" AS "orders"
                    LEFT JOIN "sales"."legacy"."customers" AS "customers" ON "orders"."customer_id" = "customers"."customer_id") AS "kr" ON "returns"."order_id" = "kr"."_lookup_key_0"
        GROUP BY "kr"."name") AS "b_returns";
