-- Atomic Token Bucket rate limiter script.
-- KEYS[1] = bucket key
-- ARGV[1] = capacity (max tokens)
-- ARGV[2] = refill_rate (tokens per second)
-- ARGV[3] = requested (tokens to consume)
-- ARGV[4] = now_ms (current UTC timestamp in milliseconds)

local capacity = tonumber(ARGV[1])
local refill_rate = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])
local now_ms = tonumber(ARGV[4])

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'last_refill_ms')
local tokens = tonumber(bucket[1])
local last_refill_ms = tonumber(bucket[2])

if tokens == nil or last_refill_ms == nil then
    tokens = capacity
    last_refill_ms = now_ms
else
    local elapsed_ms = math.max(0, now_ms - last_refill_ms)
    if refill_rate > 0 and elapsed_ms > 0 then
        local refilled = (elapsed_ms / 1000.0) * refill_rate
        tokens = math.min(capacity, tokens + refilled)
    end
    -- Keep last_refill_ms monotonic across concurrent app-side clock samples.
    last_refill_ms = math.max(last_refill_ms, now_ms)
end

local allowed = 0
local retry_after = 0

if tokens >= requested then
    tokens = tokens - requested
    allowed = 1
else
    if refill_rate > 0 then
        retry_after = math.max(1, math.ceil((requested - tokens) / refill_rate))
    else
        retry_after = 1
    end
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'last_refill_ms', tostring(last_refill_ms))

-- Keep idle buckets around long enough to refill twice from empty (minimum 60s).
local ttl_seconds = 60
if refill_rate > 0 then
    ttl_seconds = math.max(60, math.ceil(capacity / refill_rate) * 2)
end
redis.call('EXPIRE', KEYS[1], ttl_seconds)

return { allowed, capacity, math.floor(tokens), retry_after }
