SELECT "b_customers"."region"
FROM (SELECT DISTINCT "customers"."region" AS "region"
        FROM "sales"."retail"."customers" AS "customers") AS "b_customers";
