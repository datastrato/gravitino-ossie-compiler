-- Copyright 2026 Datastrato Inc.
CREATE SCHEMA IF NOT EXISTS sales.binding;
CREATE TABLE sales.binding."2024_orders" AS SELECT * FROM (VALUES (1, 150), (1, 30), (2, 200), (2, 110)) AS t(customer_ref, order_total);
CREATE TABLE sales.binding."customer-items" AS SELECT * FROM (VALUES (1, 'EAST'), (2, 'WEST')) AS t(customer_key, region);
