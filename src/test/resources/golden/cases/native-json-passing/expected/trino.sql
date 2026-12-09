SELECT "c0" AS "joined", "c1" AS "total"
FROM (SELECT LISTAGG( CAST(JSON_VALUE( JSON_OBJECT() , 'lax $V' PASSING  "numbers"."sequential_number"  AS v RETURNING BIGINT) AS VARCHAR) , ',' ON OVERFLOW ERROR) WITHIN GROUP (ORDER BY  JSON_VALUE( JSON_OBJECT() , 'lax $V' PASSING  "numbers"."sequential_number"  AS v RETURNING BIGINT)  DESC) AS "c0", SUM(JSON_VALUE( JSON_OBJECT() , 'lax $V' PASSING  "numbers"."sequential_number"  AS v RETURNING BIGINT)) AS "c1"
        FROM (SELECT sequential_number FROM TABLE(sequence(start => 1, stop => 2))) AS "numbers") AS "b_numbers";
