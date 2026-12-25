CREATE VIRTUAL TABLE sales.orders AS memory.main.orders COLUMNS (id, customer, amount) PRIMARY KEY (id)
    COMMENT 'One row for each order';
COMMENT ON VIRTUAL TABLE sales.orders COLUMN amount IS 'In euro, without VAT';
