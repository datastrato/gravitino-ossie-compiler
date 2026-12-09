SELECT "c0" + "c1" AS "combined_index"
FROM (SELECT "geometric_mean"(CAST("orders"."amount" AS DOUBLE) / "orders"."amount") AS "c0"
        FROM "sales"."legacy"."orders" AS "orders") AS "b_orders"
    CROSS JOIN (SELECT SUM("returns"."amount") AS "c1"
        FROM "sales"."legacy"."returns" AS "returns") AS "b_returns";
