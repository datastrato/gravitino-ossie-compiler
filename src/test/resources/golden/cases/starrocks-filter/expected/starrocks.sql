SELECT `b_orders`.`region`, `c0` AS `total_revenue`
FROM (SELECT `orders`.`region` AS `region`, SUM(`orders`.`amount`) AS `c0`
        FROM (SELECT `orders`.`_fact_row`, `orders`.`region`, ANY_VALUE(`orders`.`amount`) AS `amount`
                FROM (SELECT `orders`.`_fact_row`, `orders`.`amount`, `customers`.`region` AS `region`
                        FROM (SELECT `orders`.`o_custkey`, `orders`.`amount`, ROW_NUMBER() OVER () AS `_fact_row`
                                FROM `starrocks_compiler`.`orders` AS `orders`) AS `orders`
                            LEFT JOIN `starrocks_compiler`.`customers` AS `customers` ON `orders`.`o_custkey` = `customers`.`customer_id`
                        WHERE ABS(`orders`.`amount`) >= 100) AS `orders`
                GROUP BY `orders`.`_fact_row`, `orders`.`region`) AS `orders`
        GROUP BY `orders`.`region`) AS `b_orders`;
