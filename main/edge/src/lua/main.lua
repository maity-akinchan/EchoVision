#!/usr/bin/env lua5.4
-- EchoVision — main.lua
-- Lightweight coordinator: spawns inference + BLE, monitors health, controls LED.
-- Run by: bash/bootstrap.sh
-- Exit code 42 = OTA update requested (bootstrap.sh handles the apply).

-- ── Paths ─────────────────────────────────────────────────────────────────────
local HOME       = os.getenv("HOME") or "/root"
local SCRIPT_DIR = debug.getinfo(1, "S").source:match("@(.+/)[^/]+$") or "./"

-- Add script directory to Lua path so we can find settings.lua
package.path = SCRIPT_DIR .. "?.lua;" .. package.path
local settings_mod = require("settings")
local SRC_DIR    = SCRIPT_DIR:gsub("lua/$", "")         -- edge/src/
local BASH_DIR   = SRC_DIR  .. "bash"
local PY_DIR     = SRC_DIR  .. "python"
local CONFIG_DIR = HOME     .. "/.config/echovision"
local VENV_PY    = HOME     .. "/.venv/echovision/bin/python3"
local OTA_SIGNAL = CONFIG_DIR .. "/ota_signal.json"

-- Runtime dir on tmpfs — fast, auto-cleaned on reboot
local RUN_DIR    = "/tmp/echovision"

-- Named pipe paths
local PIPES = {
    detections = RUN_DIR .. "/detections.pipe",
    commands   = RUN_DIR .. "/commands.pipe",
    tts        = RUN_DIR .. "/tts.pipe",
    pairing    = RUN_DIR .. "/pairing.trigger",
}

-- ── LED (sysfs GPIO, BCM pins) ────────────────────────────────────────────────
-- DO NOT use PWM pins 12/13/18/19 — reserved for audio (snd_bcm2835).
local LED = { r = 17, g = 27, b = 22 }
-- 8 discrete colours (on/off per channel):
local COLOUR = {
    off    = {0,0,0}, red    = {1,0,0}, green  = {0,1,0},
    blue   = {0,0,1}, yellow = {1,1,0}, purple = {1,0,1},
    cyan   = {0,1,1}, white  = {1,1,1},
}

local function gpio_write(path, val)
    local f = io.open(path, "w")
    if f then f:write(tostring(val)); f:close() end
end

local function gpio_setup(pin)
    -- Export (ignore error if already exported)
    local ef = io.open("/sys/class/gpio/export", "w")
    if ef then ef:write(tostring(pin)); ef:close() end
    os.execute("sleep 0.05")
    gpio_write("/sys/class/gpio/gpio" .. pin .. "/direction", "out")
end

local function led(name)
    local c = COLOUR[name] or COLOUR.off
    for i, pin in ipairs({LED.r, LED.g, LED.b}) do
        gpio_write("/sys/class/gpio/gpio" .. pin .. "/value", c[i])
    end
end

-- ── Process helpers ───────────────────────────────────────────────────────────
local procs = {}  -- { name = pid_number }

local function spawn(name, cmd)
    local pid_file = RUN_DIR .. "/" .. name .. ".pid"
    -- Launch in background, save PID. Use single quotes to prevent /bin/sh from expanding $!
    os.execute("bash -c '" .. cmd .. " & echo $! > " .. pid_file .. "' &")
    os.execute("sleep 0.15")
    local f = io.open(pid_file, "r")
    local pid = f and tonumber(f:read("*a"))
    if f then f:close() end
    procs[name] = pid
    io.write(string.format("[coordinator] spawned %s pid=%s\n", name, tostring(pid)))
    io.flush()
end

local function alive(name)
    local pid = procs[name]
    if not pid then return false end
    -- kill -0 checks existence without sending a signal
    return os.execute("kill -0 " .. pid .. " 2>/dev/null") == true
        or os.execute("kill -0 " .. pid .. " 2>/dev/null") == 0
end

local function kill_all()
    for name, pid in pairs(procs) do
        if pid then
            os.execute("kill " .. pid .. " 2>/dev/null")
            io.write("[coordinator] killed " .. name .. "\n")
        end
    end
    procs = {}
end

-- ── Pipe creation ─────────────────────────────────────────────────────────────
local function ensure_pipe(path)
    -- Only create if it doesn't exist
    local f = io.open(path, "r")
    if f then f:close(); return end
    os.execute("mkfifo " .. path .. " 2>/dev/null")
end

-- ── Setup ─────────────────────────────────────────────────────────────────────
local function setup()
    os.execute("mkdir -p " .. CONFIG_DIR)
    os.execute("mkdir -p " .. RUN_DIR)
    for _, path in pairs(PIPES) do ensure_pipe(path) end
    for _, pin in pairs(LED) do gpio_setup(pin) end
    led("yellow")  -- booting
end

-- ── Build component commands ──────────────────────────────────────────────────
local function make_cmd(script, extra)
    return string.format("%s %s/%s --detections %s --commands %s --tts %s --config %s --pairing %s %s",
        VENV_PY, PY_DIR, script,
        PIPES.detections, PIPES.commands, PIPES.tts, CONFIG_DIR, PIPES.pairing,
        extra or "")
end

-- ── Main loop ─────────────────────────────────────────────────────────────────
local function main()
    setup()
    io.write("[coordinator] EchoVision starting\n"); io.flush()

    -- Bluetooth manager (handles pairing, stale bonds, ghost connections)
    local bt_cmd = string.format("%s %s/bt_manager.py", VENV_PY, PY_DIR)
    spawn("bt", bt_cmd)
    os.execute("sleep 2")  -- give bt_manager time to power on + start agent

    -- TTS speak daemon (reads tts.pipe, calls espeak-ng)
    spawn("speak", "bash " .. BASH_DIR .. "/speak.sh " .. PIPES.tts)

    -- Inference engine
    local inf_cmd = make_cmd("inference.py")
    spawn("inference", "libcamerify " .. inf_cmd)
    os.execute("sleep 1")  -- let inference.py open the detection pipe first

    -- BLE GATT server
    local ble_cmd = make_cmd("ble_server.py")
    spawn("ble", ble_cmd)

    led("green")  -- ready

    while true do
        -- Health-check: restart crashed processes
        for name, _ in pairs(procs) do
            if not alive(name) then
                io.write("[coordinator] " .. name .. " exited — restarting\n"); io.flush()
                led("red"); os.execute("sleep 1"); led("green")
                if name == "inference" then spawn("inference", "libcamerify " .. inf_cmd)
                elseif name == "ble"   then spawn("ble", ble_cmd)
                elseif name == "bt"    then spawn("bt", bt_cmd)
                elseif name == "speak" then
                    spawn("speak", "bash " .. BASH_DIR .. "/speak.sh " .. PIPES.tts)
                end
                os.execute("sleep 3")
            end
        end

        -- OTA signal: exit 42 so bootstrap.sh knows to apply the update
        local sig = io.open(OTA_SIGNAL, "r")
        if sig then
            sig:close(); os.remove(OTA_SIGNAL)
            io.write("[coordinator] OTA signal — shutting down children\n"); io.flush()
            led("yellow")
            kill_all()
            os.exit(42)
        end

        os.execute("sleep 2")
    end
end

main()
