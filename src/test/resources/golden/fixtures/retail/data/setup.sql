-- Copyright 2026 Datastrato Inc.
CREATE SCHEMA IF NOT EXISTS sales.mart;
CREATE TABLE sales.mart.orders AS SELECT * FROM (VALUES ('O1','C1',100),('O2','C1',200),('O3','C2',50),('O4','C3',300)) AS t(order_id,o_custkey,amount);
CREATE TABLE sales.mart.customers AS SELECT * FROM (VALUES ('C1','EAST'),('C2','EAST'),('C3','WEST'),('C4','NORTH')) AS t(customer_id,region);
CREATE TABLE sales.mart."returns" AS SELECT * FROM (VALUES ('R1','C1',25),('R2','C4',10)) AS t(return_id,customer_id,amount);
