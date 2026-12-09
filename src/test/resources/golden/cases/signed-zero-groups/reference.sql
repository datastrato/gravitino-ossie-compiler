SELECT DISTINCT single_value, double_value
FROM (VALUES (REAL '0.0', DOUBLE '0.0'),
             (REAL '-0.0', DOUBLE '-0.0')) AS v(single_value, double_value);
