-- Single-source preview cookie lookup (P7 A3).
-- KEYS[1] = dp:pages:pv:ck:<installationId>:<cookieSha256>
local payload = redis.call('GET', KEYS[1])
if not payload then
    return {'ERR_MISSING', ''}
end
return {'OK', payload}
