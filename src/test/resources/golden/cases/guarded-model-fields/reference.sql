SELECT count(IF(active, date_parse(raw_date, '%Y-%m-%d'), NULL)) AS dates,
       count(IF(active, random(bound), NULL)) AS samples
FROM (VALUES (true, '2020-01-01', 9), (false, 'bad', -1)) AS t(active, raw_date, bound)
WHERE IF(active, date_parse(raw_date, '%Y-%m-%d') IS NOT NULL AND random(bound) IS NOT NULL, true);
