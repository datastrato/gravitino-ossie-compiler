SELECT category, SUM(amount) FILTER (WHERE amount > 0) AS positive
FROM (VALUES ('a', 2), ('a', -7), ('b', -3), ('\N', 4), (NULL, 5)) AS v(category, amount)
GROUP BY category
ORDER BY category ASC NULLS LAST;
