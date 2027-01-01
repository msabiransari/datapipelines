-- Single-source atomic live preview handoff mint (P7 A3, Redis 7 EVALSHA only for pages-handoff).
-- KEYS[1] = dp:pages:pv:tok:<installationId>:<tokenSha256>
-- ARGV[1] = canonical preview snapshot JSON
-- ARGV[2] = TTL in milliseconds (positive integer)
local ok = redis.call('SET', KEYS[1], ARGV[1], 'PX', tonumber(ARGV[2]), 'NX')
if not ok then
    return {'ERR_DUP', ''}
end
return {'OK', ''}
