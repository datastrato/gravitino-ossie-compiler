SELECT i.i_category, c.c_current_addr_sk, SUM(f.ss_net_paid) AS total
FROM tpcds.sf1.store_sales AS f
LEFT JOIN tpcds.sf1.item AS i ON f.ss_item_sk = i.i_item_sk
LEFT JOIN tpcds.sf1.customer AS c ON f.ss_customer_sk = c.c_customer_sk
WHERE f.ss_ticket_number < 1000
GROUP BY i.i_category, c.c_current_addr_sk;
