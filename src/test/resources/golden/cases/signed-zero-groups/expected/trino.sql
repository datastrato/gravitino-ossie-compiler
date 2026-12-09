SELECT "b_samples"."single_value", "b_samples"."double_value"
FROM (SELECT DISTINCT "samples"."single_value" AS "single_value", "samples"."double_value" AS "double_value"
        FROM (SELECT * FROM (VALUES (REAL '-0.0', DOUBLE '-0.0'),
                     (REAL '0.0', DOUBLE '0.0')) AS v(single_value, double_value)) AS "samples") AS "b_samples";
