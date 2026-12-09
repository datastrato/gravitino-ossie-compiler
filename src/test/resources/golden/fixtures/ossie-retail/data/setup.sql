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

CREATE SCHEMA IF NOT EXISTS sales.retail;

CREATE TABLE sales.retail.customers (
  customer_id VARCHAR,
  region      VARCHAR
);

INSERT INTO sales.retail.customers VALUES
  ('C1', 'EAST'),
  ('C2', 'EAST'),
  ('C3', 'WEST'),
  ('C4', 'NORTH');

CREATE TABLE sales.retail.orders (
  order_id    VARCHAR,
  customer_id VARCHAR,
  amount      INTEGER
);

INSERT INTO sales.retail.orders VALUES
  ('O1', 'C1', 100),
  ('O2', 'C1', 200),
  ('O3', 'C2',  50),
  ('O4', 'C3', 300);

CREATE TABLE sales.retail."returns" (
  return_id   VARCHAR,
  customer_id VARCHAR,
  amount      INTEGER
);

INSERT INTO sales.retail."returns" VALUES
  ('R1', 'C1', 25),
  ('R2', 'C4', 10);

CREATE TABLE sales.retail.visits (
  visit_id    VARCHAR,
  customer_id VARCHAR
);

INSERT INTO sales.retail.visits VALUES
  ('V1', 'C4'),
  ('V2', 'C4'),
  ('V3', 'C3');

CREATE TABLE sales.retail.tickets (
  ticket_id VARCHAR
);
