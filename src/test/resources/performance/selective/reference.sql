SELECT SUM(ss_net_paid) AS total FROM tpcds.sf1.store_sales WHERE ss_ticket_number < 1000;
