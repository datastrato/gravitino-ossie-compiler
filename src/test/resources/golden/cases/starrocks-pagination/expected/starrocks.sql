SELECT `keys`.`region`, `c0` AS `total_revenue`, `c1` AS `total_returns`
FROM (SELECT `branch_rows`.`region`, ANY_VALUE(`branch_rows`.`c0`) AS `c0`, ANY_VALUE(`branch_rows`.`c1`) AS `c1`
        FROM (SELECT `b_orders`.`region`, `b_orders`.`c0` AS `c0`, NULL AS `c1`, 0 AS `branch_id`
                    FROM (SELECT `orders`.`region` AS `region`, SUM(`orders`.`amount`) AS `c0`
                            FROM (SELECT `orders`.`_fact_row`, `orders`.`region`, ANY_VALUE(`orders`.`amount`) AS `amount`
                                    FROM (SELECT `orders`.`_fact_row`, `orders`.`amount`, `customers`.`region` AS `region`
                                            FROM (SELECT `orders`.`o_custkey`, `orders`.`amount`, ROW_NUMBER() OVER () AS `_fact_row`
                                                    FROM `starrocks_compiler`.`orders` AS `orders`) AS `orders`
                                                LEFT JOIN `starrocks_compiler`.`customers` AS `customers` ON `orders`.`o_custkey` = `customers`.`customer_id`) AS `orders`
                                    GROUP BY `orders`.`_fact_row`, `orders`.`region`) AS `orders`
                            GROUP BY `orders`.`region`) AS `b_orders`
                    UNION ALL
                    SELECT `b_returns`.`region`, NULL AS `c0`, `b_returns`.`c1` AS `c1`, 1 AS `branch_id`
                    FROM (SELECT `returns`.`region` AS `region`, SUM(`returns`.`amount`) AS `c1`
                            FROM (SELECT `returns`.`_fact_row`, `returns`.`region`, ANY_VALUE(`returns`.`amount`) AS `amount`
                                    FROM (SELECT `returns`.`_fact_row`, `returns`.`amount`, `customers`.`region` AS `region`
                                            FROM (SELECT `returns`.`customer_id`, `returns`.`amount`, ROW_NUMBER() OVER () AS `_fact_row`
                                                    FROM `starrocks_compiler`.`returns` AS `returns`) AS `returns`
                                                LEFT JOIN `starrocks_compiler`.`customers` AS `customers` ON `returns`.`customer_id` = `customers`.`customer_id`) AS `returns`
                                    GROUP BY `returns`.`_fact_row`, `returns`.`region`) AS `returns`
                            GROUP BY `returns`.`region`) AS `b_returns`) AS `branch_rows`
        GROUP BY `branch_rows`.`region`) AS `keys`
ORDER BY `region` NULLS LAST
LIMIT 2 OFFSET 1;
