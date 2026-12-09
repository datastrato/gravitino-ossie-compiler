SELECT TRY_CAST('invalid' AS INTEGER) FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts);
