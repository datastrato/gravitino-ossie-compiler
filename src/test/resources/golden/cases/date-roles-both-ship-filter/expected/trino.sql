SELECT "b_orders"."order_month", "b_orders"."ship_month", "c0" AS "revenue"
FROM (SELECT "kr"."order_month" AS "order_month", "kr_"."ship_month" AS "ship_month", SUM("orders"."amount") AS "c0"
        FROM "sales"."date_roles"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "date_dim"."day_key" ELSE "orders"."order_date_key" END AS "_lookup_key_0", "date_dim"."month_label" AS "order_month"
                FROM "sales"."date_roles"."date_dim" AS "date_dim") AS "kr" ON "orders"."order_date_key" = "kr"."_lookup_key_0"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "j1"."day_key" ELSE "orders"."ship_date_key" END AS "_lookup_key_0", "j1"."month_label" AS "ship_month"
                FROM "sales"."date_roles"."date_dim" AS "j1") AS "kr_" ON "orders"."ship_date_key" = "kr_"."_lookup_key_0"
        WHERE "kr_"."ship_month" = 'Feb'
        GROUP BY "kr"."order_month", "kr_"."ship_month") AS "b_orders";
