SELECT x AS mixed, y AS "MiXeD"
FROM (VALUES (1, 21, true), (2, 23, false), (3, 22, true)) AS t(x, y, active)
WHERE active
ORDER BY y DESC
LIMIT 2;
