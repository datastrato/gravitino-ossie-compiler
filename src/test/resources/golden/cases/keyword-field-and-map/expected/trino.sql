SELECT "b_orders"."tags", "b_orders"."parts", "c0" AS "total"
FROM (SELECT "orders"."tags" AS "tags", CAST(MAP(ARRAY[ARRAY['a, b'], ARRAY['a', 'b']], ARRAY[11, 22]) AS MAP ( ARRAY ( VARCHAR ) , INTEGER )) AS "parts", SUM("orders"."amount") AS "c0"
        FROM "sales"."default"."keyword_map" AS "orders"
        WHERE "orders"."quantity" = 1
        GROUP BY "orders"."tags", CAST(MAP(ARRAY[ARRAY['a, b'], ARRAY['a', 'b']], ARRAY[11, 22]) AS MAP ( ARRAY ( VARCHAR ) , INTEGER ))) AS "b_orders";
