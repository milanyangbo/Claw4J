delete from business.order_item;

delete from business.sales_order;

delete from business.customer;

delete from business.region;

insert into business.region (code, name)
values ('east', '华东'), ('south', '华南'), ('north', '华北');

insert into business.customer (code, name, region_code)
values ('C-EAST-01', '华东客户一', 'east'),
       ('C-EAST-02', '华东客户二', 'east'),
       ('C-SOUTH-01', '华南客户一', 'south'),
       ('C-NORTH-01', '华北客户一', 'north');

insert into business.sales_order (order_no, customer_id, region_code, order_date, status)
select seed.order_no,
       c.id,
       seed.region_code,
       seed.order_date::date,
       seed.status
from (values
          ('SO-LAST-05', 'C-NORTH-01', 'north', '2026-11-16', 'PAID'),
          ('SO-LAST-01', 'C-EAST-01', 'east', '2026-11-17', 'PAID'),
          ('SO-LAST-03', 'C-EAST-02', 'east', '2026-11-18', 'CANCELLED'),
          ('SO-LAST-02', 'C-EAST-01', 'east', '2026-11-19', 'SHIPPED'),
          ('SO-LAST-04', 'C-SOUTH-01', 'south', '2026-11-20', 'PAID'),
          ('SO-THIS-01', 'C-EAST-02', 'east', '2026-11-23', 'PAID'),
          ('SO-OLD-01', 'C-EAST-01', 'east', '2026-11-02', 'PAID')
     ) as seed(order_no, customer_code, region_code, order_date, status)
         join business.customer c on c.code = seed.customer_code;

insert into business.order_item (order_id, product_name, quantity, unit_price)
select o.id, seed.product_name, seed.quantity, seed.unit_price
from (values
          ('SO-LAST-01', '标准版 License', 3, 12000.00),
          ('SO-LAST-01', '实施服务', 2, 9000.00),
          ('SO-LAST-02', '旗舰版 License', 5, 14880.00),
          ('SO-LAST-03', '旗舰版 License', 1, 50000.00),
          ('SO-LAST-04', '标准版 License', 4, 6500.00),
          ('SO-LAST-05', '实施服务', 1, 31500.00),
          ('SO-THIS-01', '旗舰版 License', 1, 99999.00),
          ('SO-OLD-01', '标准版 License', 1, 77777.00)
     ) as seed(order_no, product_name, quantity, unit_price)
         join business.sales_order o on o.order_no = seed.order_no;
