SELECT "b_facts"."mixed", "b_facts"."_output_0" AS "MiXeD"
FROM (SELECT DISTINCT "facts"."x" AS "mixed", "facts"."y" AS "_output_0"
        FROM (SELECT * FROM (VALUES (1, 21, true), (2, 23, false), (3, 22, true)) AS t(x, y, active)) AS "facts"
        WHERE CAST(ROW("facts"."active") AS ROW ( active BOOLEAN ))."active") AS "b_facts"
ORDER BY 2 DESC NULLS FIRST, 1 NULLS LAST
LIMIT 2;
