-- Licensed to the Apache Software Foundation (ASF) under one
-- or more contributor license agreements.  See the NOTICE file
-- distributed with this work for additional information
-- regarding copyright ownership.  The ASF licenses this file
-- to you under the Apache License, Version 2.0 (the
-- "License"); you may not use this file except in compliance
-- with the License.  You may obtain a copy of the License at
--
--   http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing,
-- software distributed under the License is distributed on an
-- "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
-- KIND, either express or implied.  See the License for the
-- specific language governing permissions and limitations
-- under the License.

CREATE SCHEMA IF NOT EXISTS sales.stores;

CREATE TABLE sales.stores.date_dim (
  date_id VARCHAR,
  d_year  INTEGER
);

INSERT INTO sales.stores.date_dim VALUES
  ('D2023', 2023),
  ('D2024a', 2024),
  ('D2024b', 2024);

CREATE TABLE sales.stores.item (
  item_id VARCHAR,
  brand   VARCHAR
);

INSERT INTO sales.stores.item VALUES
  ('I1', 'Acme'),
  ('I2', 'Beta');

CREATE TABLE sales.stores.store (
  store_id        VARCHAR,
  state           VARCHAR,
  closing_date_id VARCHAR
);

INSERT INTO sales.stores.store VALUES
  ('S1', 'CA', 'D2024b'),
  ('S2', 'NY', 'D2024a');

CREATE TABLE sales.stores.customers (
  customer_id VARCHAR,
  region      VARCHAR
);

INSERT INTO sales.stores.customers VALUES
  ('C1', 'EAST'),
  ('C2', 'WEST'),
  ('C3', NULL);

CREATE TABLE sales.stores.store_sales (
  sale_id      VARCHAR,
  item_id      VARCHAR,
  sale_date_id VARCHAR,
  store_id     VARCHAR,
  customer_id  VARCHAR,
  sales_amount INTEGER
);

INSERT INTO sales.stores.store_sales VALUES
  ('SS1', 'I1', 'D2023',  'S1', 'C1',  100),
  ('SS2', 'I1', 'D2024a', 'S1', 'C2',  200),
  ('SS3', 'I2', 'D2024a', 'S2', 'C1',   50),
  ('SS4', 'I1', 'D2023',  'S1', NULL,   25),
  ('SS5', 'I2', 'D2024a', 'S2', 'C3',   40);

CREATE TABLE sales.stores.store_returns (
  return_id      VARCHAR,
  item_id        VARCHAR,
  return_date_id VARCHAR,
  return_amount  INTEGER
);

INSERT INTO sales.stores.store_returns VALUES
  ('SR1', 'I1', 'D2023',  10),
  ('SR2', 'I2', 'D2024a',  5);
