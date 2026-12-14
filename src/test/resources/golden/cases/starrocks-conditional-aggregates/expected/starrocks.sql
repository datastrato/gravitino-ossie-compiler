SELECT `keys`.`region`, `c0` AS `paid_amount`, `c1` AS `paid_count`, `c2` AS `distinct_paid`, `c3` AS `total_returns`
FROM (SELECT `branch_rows`.`region`, ANY_VALUE(`branch_rows`.`c0`) AS `c0`, CASE WHEN MAX(`branch_rows`.`branch_id` = 0) THEN ANY_VALUE(`branch_rows`.`c1`) ELSE 0 END AS `c1`, CASE WHEN MAX(`branch_rows`.`branch_id` = 0) THEN ANY_VALUE(`branch_rows`.`c2`) ELSE 0 END AS `c2`, ANY_VALUE(`branch_rows`.`c3`) AS `c3`
        FROM (SELECT `b_orders`.`region`, `b_orders`.`c0` AS `c0`, `b_orders`.`c1` AS `c1`, `b_orders`.`c2` AS `c2`, NULL AS `c3`, 0 AS `branch_id`
                    FROM (SELECT `orders`.`region` AS `region`, SUM(CASE WHEN `orders`.`amount` >= 100 THEN `orders`.`amount` ELSE NULL END) AS `c0`, COUNT(CASE WHEN `orders`.`amount` >= 100 THEN 1 ELSE NULL END) AS `c1`, COUNT(DISTINCT CASE WHEN `orders`.`amount` >= 100 THEN `orders`.`amount` ELSE NULL END) AS `c2`
                            FROM (SELECT `orders`.`_fact_row`, `orders`.`region`, ANY_VALUE(`orders`.`amount`) AS `amount`
                                    FROM (SELECT `orders`.`_fact_row`, `orders`.`amount`, `customers`.`region` AS `region`
                                            FROM (SELECT `orders`.`o_custkey`, `orders`.`amount`, ROW_NUMBER() OVER () AS `_fact_row`
                                                    FROM `starrocks_compiler`.`orders` AS `orders`) AS `orders`
                                                LEFT JOIN `starrocks_compiler`.`customers` AS `customers` ON `orders`.`o_custkey` = `customers`.`customer_id`) AS `orders`
                                    GROUP BY `orders`.`_fact_row`, `orders`.`region`) AS `orders`
                            GROUP BY `orders`.`region`) AS `b_orders`
                    UNION ALL
                    SELECT `b_returns`.`region`, NULL AS `c0`, NULL AS `c1`, NULL AS `c2`, `b_returns`.`c3` AS `c3`, 1 AS `branch_id`
                    FROM (SELECT `returns`.`region` AS `region`, SUM(`returns`.`amount`) AS `c3`
                            FROM (SELECT `returns`.`_fact_row`, `returns`.`region`, ANY_VALUE(`returns`.`amount`) AS `amount`
                                    FROM (SELECT `returns`.`_fact_row`, `returns`.`amount`, `customers`.`region` AS `region`
                                            FROM (SELECT `returns`.`customer_id`, `returns`.`amount`, ROW_NUMBER() OVER () AS `_fact_row`
                                                    FROM `starrocks_compiler`.`returns` AS `returns`) AS `returns`
                                                LEFT JOIN `starrocks_compiler`.`customers` AS `customers` ON `returns`.`customer_id` = `customers`.`customer_id`) AS `returns`
                                    GROUP BY `returns`.`_fact_row`, `returns`.`region`) AS `returns`
                            GROUP BY `returns`.`region`) AS `b_returns`) AS `branch_rows`
        GROUP BY `branch_rows`.`region`) AS `keys`;
