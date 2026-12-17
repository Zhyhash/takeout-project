INSERT INTO mq_queue (queue_name)
VALUES ('order.paid.queue')
ON DUPLICATE KEY UPDATE queue_name = queue_name;
