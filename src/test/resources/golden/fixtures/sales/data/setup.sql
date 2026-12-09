-- Copyright 2026 Datastrato Inc.
CREATE SCHEMA IF NOT EXISTS sales.legacy;
CREATE TABLE sales.legacy.orders AS SELECT * FROM (VALUES
 (1, DATE '2024-01-15','COMPLETE',100,1,10),
 (2, DATE '2024-01-16','PENDING',50,1,10),
 (3, DATE '2024-02-20','COMPLETE',75,2,20)
) AS t(order_id,order_date,order_status,amount,customer_id,region_id);
CREATE TABLE sales.legacy.customers AS SELECT * FROM (VALUES (1,'Alice',10),(2,'Ben',20)) AS t(customer_id,name,region_id);
CREATE TABLE sales.legacy.regions AS SELECT * FROM (VALUES (10,'EAST'),(20,'WEST')) AS t(region_id,region_name);
CREATE TABLE sales.legacy."returns" AS SELECT * FROM (VALUES (1,1,10),(2,3,20)) AS t(return_id,order_id,amount);
