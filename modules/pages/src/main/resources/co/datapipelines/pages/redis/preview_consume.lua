-- Single-source atomic single-use preview exchange consume + cookie write (P7 A3).
-- KEYS[1] = dp:pages:pv:tok:<installationId>:<tokenSha256>
-- KEYS[2] = dp:pages:pv:ck:<installationId>:<cookieSha256>
-- ARGV[1] = cookie TTL in milliseconds (positive integer)
local payload = redis.call('GET', KEYS[1])
if not payload then
    return {'ERR_MISSING', ''}
end
redis.call('DEL', KEYS[1])
redis.call('SET', KEYS[2], payload, 'PX', tonumber(ARGV[1]), 'NX')
return {'OK', payload}
