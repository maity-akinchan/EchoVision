-- EchoVision — settings.lua
-- JSON config read/write using lua-cjson (apt: lua-cjson, zero compilation).
local cjson = require("cjson")

local M = {}

M.CONFIG_DIR    = (os.getenv("HOME") or "/root") .. "/.config/echovision"
M.SETTINGS_FILE = M.CONFIG_DIR .. "/settings.json"

M.DEFAULTS = {
    inference_model        = "yolox",
    inference_delay        = 0.05,
    volume                 = 50,
    inference_running      = true,
    silence_timer_duration = 5.0,
    language               = "en",
    deep_sleep_threshold   = 30.0,
}

function M.load()
    local f = io.open(M.SETTINGS_FILE, "r")
    if not f then return M.defaults() end
    local raw = f:read("*a"); f:close()
    local ok, data = pcall(cjson.decode, raw)
    if not ok then return M.defaults() end
    local s = M.defaults()
    for k, v in pairs(data) do s[k] = v end
    return s
end

function M.defaults()
    local s = {}
    for k, v in pairs(M.DEFAULTS) do s[k] = v end
    return s
end

function M.save(settings)
    os.execute("mkdir -p " .. M.CONFIG_DIR)
    local f = io.open(M.SETTINGS_FILE, "w")
    if not f then return false end
    f:write(cjson.encode(settings)); f:close()
    return true
end

-- Returns file mtime (seconds), or 0 on error.
function M.mtime()
    local h = io.popen("stat -c %Y " .. M.SETTINGS_FILE .. " 2>/dev/null")
    if not h then return 0 end
    local t = tonumber(h:read("*a")) or 0; h:close()
    return t
end

return M
