SELECT "b_numbers"."difference"
FROM (SELECT DISTINCT 2024 - 12 - 31 AS "difference"
        FROM (SELECT 1) AS "numbers") AS "b_numbers";
