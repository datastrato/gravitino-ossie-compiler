SELECT i_category, SUM(sales) AS sales, SUM(refunds) AS refunds FROM (
 SELECT i_category, SUM(ss_net_paid) AS sales, NULL AS refunds FROM tpcds.sf1.store_sales
 LEFT JOIN tpcds.sf1.item ON ss_item_sk=i_item_sk GROUP BY i_category
 UNION ALL
 SELECT i_category, NULL AS sales, SUM(sr_return_amt) AS refunds FROM tpcds.sf1.store_returns
 LEFT JOIN tpcds.sf1.item ON sr_item_sk=i_item_sk GROUP BY i_category
) totals GROUP BY i_category;
