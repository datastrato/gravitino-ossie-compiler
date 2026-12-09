-- Copyright 2026 Datastrato Inc.
CREATE TABLE sales.default.keyword_map (quantity INTEGER, amount INTEGER, tags MAP(VARCHAR, INTEGER));
-- The two entries belong to one tag map; their order has no effect on grouping.
INSERT INTO sales.default.keyword_map VALUES
  (1, 4, MAP(ARRAY['a;key', 'b'], ARRAY[1, 2])),
  (0, 12, MAP(ARRAY['b', 'a;key'], ARRAY[2, 1]));
