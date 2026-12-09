SELECT amount FROM (VALUES (1, 8, ARRAY[-1, 2])) AS v(amount, x, amounts) WHERE any_match(amounts, x -> x > 0);
