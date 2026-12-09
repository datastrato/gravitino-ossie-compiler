-- Copyright 2026 Datastrato Inc.
CREATE SCHEMA IF NOT EXISTS sales.date_roles;
CREATE TABLE sales.date_roles.orders AS SELECT * FROM (VALUES (1, 1, 2, 100), (2, 2, 1, 40)) AS t(order_id, order_date_key, ship_date_key, amount);
CREATE TABLE sales.date_roles.date_dim AS SELECT * FROM (VALUES (1, 'Jan', 24), (1, 'Jan', 24), (2, 'Feb', 25)) AS t(day_key, month_label, period_key);
CREATE TABLE sales.date_roles.calendar_period AS SELECT * FROM (VALUES (24, 'Y24'), (25, 'Y25')) AS t(period_key, year_label);
