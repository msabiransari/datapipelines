-- Single-source shared Redis Pages admission: fixed-window rate limits + renewable token leases (P7 A2/A3).
-- Mode in ARGV[1]:
--   RATE_CHECK:
--     KEYS[1] = client window key, KEYS[2] = site window key
--     ARGV[2] = client limit, ARGV[3] = site limit, ARGV[4] = window TTL ms
--     Returns {'OK'} or {'FULL', 'client'|'site'}
--   LEASE_ACQUIRE:
--     KEYS[1] = site lease hash, KEYS[2] = installation lease hash
--     ARGV[2] = token, ARGV[3] = nowMs, ARGV[4] = expiresAtMs, ARGV[5] = siteCap, ARGV[6] = instCap, ARGV[7] = keyTtlMs
--     Returns {'OK'} or {'FULL', 'site'|'installation'}
--   LEASE_RENEW:
--     KEYS[1] = site lease hash, KEYS[2] = installation lease hash
--     ARGV[2] = token, ARGV[3] = nowMs, ARGV[4] = newExpiresAtMs, ARGV[5] = keyTtlMs
--     Returns {'OK'} or {'LOST'}
--   LEASE_RELEASE:
--     KEYS[1] = site lease hash, KEYS[2] = installation lease hash
--     ARGV[2] = token
--     Returns {'OK'}
--   LEASE_CHECK:
--     KEYS[1] = site lease hash, KEYS[2] = installation lease hash
--     ARGV[2] = token, ARGV[3] = nowMs
--     Returns {'OK'} or {'LOST'}
local mode = ARGV[1]

local function prune_and_count(key, nowMs)
    local entries = redis.call('HGETALL', key)
    local count = 0
    for i = 1, #entries, 2 do
        local exp = tonumber(entries[i + 1])
        if not exp or exp <= nowMs then
            redis.call('HDEL', key, entries[i])
        else
            count = count + 1
        end
    end
    return count
end

if mode == 'RATE_CHECK' then
    local clientLimit = tonumber(ARGV[2])
    local siteLimit = tonumber(ARGV[3])
    local ttlMs = tonumber(ARGV[4])
    local c = tonumber(redis.call('GET', KEYS[1]) or '0')
    if c >= clientLimit then
        return {'FULL', 'client'}
    end
    local s = tonumber(redis.call('GET', KEYS[2]) or '0')
    if s >= siteLimit then
        return {'FULL', 'site'}
    end
    local nc = redis.call('INCR', KEYS[1])
    if nc == 1 then redis.call('PEXPIRE', KEYS[1], ttlMs) end
    local ns = redis.call('INCR', KEYS[2])
    if ns == 1 then redis.call('PEXPIRE', KEYS[2], ttlMs) end
    return {'OK', ''}
elseif mode == 'LEASE_ACQUIRE' then
    local token = ARGV[2]
    local nowMs = tonumber(ARGV[3])
    local expMs = tonumber(ARGV[4])
    local siteCap = tonumber(ARGV[5])
    local instCap = tonumber(ARGV[6])
    local ttlMs = tonumber(ARGV[7])
    local sc = prune_and_count(KEYS[1], nowMs)
    if sc >= siteCap then
        return {'FULL', 'site'}
    end
    local ic = prune_and_count(KEYS[2], nowMs)
    if ic >= instCap then
        return {'FULL', 'installation'}
    end
    redis.call('HSET', KEYS[1], token, tostring(expMs))
    redis.call('HSET', KEYS[2], token, tostring(expMs))
    redis.call('PEXPIRE', KEYS[1], ttlMs)
    redis.call('PEXPIRE', KEYS[2], ttlMs)
    return {'OK', ''}
elseif mode == 'LEASE_RENEW' then
    local token = ARGV[2]
    local nowMs = tonumber(ARGV[3])
    local newExp = tonumber(ARGV[4])
    local ttlMs = tonumber(ARGV[5])
    local se = tonumber(redis.call('HGET', KEYS[1], token) or '0')
    local ie = tonumber(redis.call('HGET', KEYS[2], token) or '0')
    if se <= nowMs or ie <= nowMs then
        return {'LOST', ''}
    end
    redis.call('HSET', KEYS[1], token, tostring(newExp))
    redis.call('HSET', KEYS[2], token, tostring(newExp))
    redis.call('PEXPIRE', KEYS[1], ttlMs)
    redis.call('PEXPIRE', KEYS[2], ttlMs)
    return {'OK', ''}
elseif mode == 'LEASE_RELEASE' then
    local token = ARGV[2]
    redis.call('HDEL', KEYS[1], token)
    redis.call('HDEL', KEYS[2], token)
    return {'OK', ''}
elseif mode == 'LEASE_CHECK' then
    local token = ARGV[2]
    local nowMs = tonumber(ARGV[3])
    local se = tonumber(redis.call('HGET', KEYS[1], token) or '0')
    local ie = tonumber(redis.call('HGET', KEYS[2], token) or '0')
    if se <= nowMs or ie <= nowMs then
        return {'LOST', ''}
    end
    return {'OK', ''}
end
return {'ERR', 'unknown_mode'}
