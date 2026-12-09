SELECT "b_facts"."category", "c0" AS "positive"
FROM (SELECT "facts"."category" AS "category", SUM(CASE WHEN "facts"."amount" > 0 THEN "facts"."amount" ELSE NULL END) AS "c0"
        FROM (SELECT *
                FROM (VALUES ROW('a', 2),
                            ROW('a', -7),
                            ROW('b', -3),
                            ROW('\N', 4),
                            ROW(NULL, 5)) AS "v" ("category", "amount")) AS "facts"
        GROUP BY "facts"."category") AS "b_facts"
ORDER BY CASE WHEN "category" IS NULL THEN 1 ELSE 0 END, "category";
