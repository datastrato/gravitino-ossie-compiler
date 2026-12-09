SELECT SUM(amount) FILTER (WHERE amount > 0) FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts);
