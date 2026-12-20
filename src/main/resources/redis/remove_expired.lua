-- Removes a job from jobs:processing only if its lease deadline has passed.
-- KEYS[1] jobs:processing
-- ARGV[1] jobId   ARGV[2] now in epoch ms
-- Returns 1 if the entry was removed, 0 if it is missing or was renewed in the meantime.
-- The reaper reads expired entries first and acts on them later. A worker may renew or re-claim the job in
-- between, and a plain ZREM would then delete a live lease.
local score = redis.call('ZSCORE', KEYS[1], ARGV[1])
if score and tonumber(score) <= tonumber(ARGV[2]) then
    return redis.call('ZREM', KEYS[1], ARGV[1])
end
return 0
