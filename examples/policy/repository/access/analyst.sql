CREATE ROLE analyst;
ALTER ROLE analyst SET COMMENT 'Sales analysts';
GRANT CATALOG sales TO ROLE analyst WITH (select) MAIN;
GRANT TABLE sales.orders TO ROLE analyst WITH (select) MASK (customer AS left(customer, 1) || '…');
