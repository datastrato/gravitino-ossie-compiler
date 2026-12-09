SELECT "b_orders"."order_month", "b_orders"."placed_day", "c0" AS "revenue"
FROM (SELECT "kr"."order_month" AS "order_month", "kr"."placed_day" AS "placed_day", SUM("orders"."amount") AS "c0"
        FROM "sales"."date_roles"."orders" AS "orders"
            LEFT JOIN LATERAL (SELECT DISTINCT CASE WHEN TRUE THEN "date_dim"."day_key" ELSE "orders"."order_date_key" END AS "_lookup_key_0", "date_dim"."month_label" AS "order_month", "date_dim"."day_key" AS "placed_day"
                FROM "sales"."date_roles"."date_dim" AS "date_dim") AS "kr" ON "orders"."order_date_key" = "kr"."_lookup_key_0"
        GROUP BY "kr"."order_month", "kr"."placed_day") AS "b_orders";
