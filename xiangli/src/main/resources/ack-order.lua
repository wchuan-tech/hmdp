-- 主流只有一个消费组时，成功 ACK 的消息可立即回收。
-- 若将来引入其他消费组，保留原文供其读取，达到积压上限后停止接单。
local count = redis.call('XACK', KEYS[1], ARGV[1], ARGV[2])
if count == 1 and #redis.call('XINFO', 'GROUPS', KEYS[1]) == 1 then
    redis.call('XDEL', KEYS[1], ARGV[2])
end
return count
