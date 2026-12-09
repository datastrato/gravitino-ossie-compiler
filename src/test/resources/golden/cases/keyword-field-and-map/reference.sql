SELECT CAST(MAP(ARRAY['b', 'a;key'], ARRAY[2, 1]) AS MAP(VARCHAR, INTEGER)) AS tags,
       CAST(MAP(ARRAY[ARRAY['a', 'b'], ARRAY['a, b']], ARRAY[22, 11]) AS MAP(ARRAY(VARCHAR), INTEGER)) AS parts,
       SUM(amount) AS total
FROM sales.default.keyword_map
WHERE quantity = 1;
