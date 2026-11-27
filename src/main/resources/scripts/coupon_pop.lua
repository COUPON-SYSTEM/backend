-- scripts/coupon_pop.lua
-- push_if_under_limit.lua는 RPUSH(오른쪽 삽입)이므로 LPOP(왼쪽 추출)으로 꺼내야 FIFO(선착순)가 된다.
local result = {}
for i = 1, tonumber(ARGV[1]) do
  local val = redis.call('LPOP', KEYS[1])
  if not val then break end
  table.insert(result, val)
end
return result