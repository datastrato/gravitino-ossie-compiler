SELECT "b_buckets"."bucket", 40 + 2 AS "constant_count"
FROM (SELECT DISTINCT "buckets"."bucket" AS "bucket"
        FROM (SELECT bucket FROM (VALUES (1), (1), (7)) AS v(bucket)) AS "buckets") AS "b_buckets";
