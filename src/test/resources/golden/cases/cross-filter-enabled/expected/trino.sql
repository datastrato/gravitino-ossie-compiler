SELECT "c0" AS "total_revenue"
FROM (SELECT SUM("orders"."amount") AS "c0"
        FROM (SELECT "orders"."_fact_row", ANY_VALUE("orders"."amount") AS "amount"
                FROM (SELECT "orders"."_fact_row", "orders"."amount"
                        FROM (SELECT "orders"."o_custkey", "orders"."amount", ROW_NUMBER() OVER () AS "_fact_row"
                                FROM "sales"."mart"."orders" AS "orders") AS "orders"
                            LEFT JOIN "sales"."mart"."customers" AS "customers" ON "orders"."o_custkey" = "customers"."customer_id"
                        WHERE "orders"."amount" > 100 AND "customers"."region" = 'EAST') AS "orders"
                GROUP BY "orders"."_fact_row") AS "orders") AS "b_orders";
