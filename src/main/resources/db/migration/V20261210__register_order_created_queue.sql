INSERT INTO mq_queue (queue_name)
VALUES ('order.created.queue')
ON DUPLICATE KEY UPDATE queue_name = queue_name;
