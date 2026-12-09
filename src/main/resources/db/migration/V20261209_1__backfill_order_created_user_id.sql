UPDATE mq_outbox AS outbox
JOIN orders AS orders
    ON orders.id = CASE
        WHEN JSON_TYPE(JSON_EXTRACT(outbox.payload, '$.orderId')) = 'INTEGER'
            THEN JSON_VALUE(outbox.payload, '$.orderId' RETURNING UNSIGNED NULL ON EMPTY NULL ON ERROR)
        ELSE NULL
    END
SET outbox.payload = JSON_SET(outbox.payload, '$.userId', orders.user_id),
    outbox.update_time = outbox.update_time
WHERE outbox.is_finish = FALSE
  AND outbox.`exchange` = 'order.exchange'
  AND outbox.routing_key = 'order.created'
  AND (outbox.message_type = 'order.created' OR outbox.message_type IS NULL)
  AND JSON_TYPE(JSON_EXTRACT(outbox.payload, '$.orderId')) = 'INTEGER'
  AND (
      JSON_CONTAINS_PATH(outbox.payload, 'one', '$.userId') = 0
      OR JSON_TYPE(JSON_EXTRACT(outbox.payload, '$.userId')) = 'NULL'
  );
