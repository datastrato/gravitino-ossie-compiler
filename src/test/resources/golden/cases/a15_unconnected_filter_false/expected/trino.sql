SELECT "c0" AS "total_revenue", "c1" AS "ticket_count"
FROM (SELECT SUM("orders"."amount") AS "c0"
        FROM "sales"."retail"."orders" AS "orders"
        WHERE FALSE) AS "b_orders"
    CROSS JOIN (SELECT COUNT(*) AS "c1"
        FROM "sales"."retail"."tickets" AS "tickets"
        WHERE FALSE) AS "b_tickets";
