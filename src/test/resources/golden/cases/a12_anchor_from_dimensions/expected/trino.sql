SELECT "b_orders"."order_id", "b_orders"."region"
FROM (SELECT DISTINCT "orders"."order_id" AS "order_id", "kr"."region" AS "region"
        FROM "sales"."retail"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "customers"."customer_id" ELSE "orders"."customer_id" END AS "_lookup_key_0", "customers"."region" AS "region"
                FROM "sales"."retail"."customers" AS "customers") AS "kr" ON "orders"."customer_id" = "kr"."_lookup_key_0"
        WHERE "orders"."amount" > 100) AS "b_orders";
