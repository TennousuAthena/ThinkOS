-- Weather owns data only. All drawing, animation, input and settings belong to the OS.
local forecast, condition, providers = require("forecast"), require("codes"), require("providers")
local raw, refreshTimer, minuteTimer, previousConfig
-- What stops the plugin from asking (a missing key), and what went wrong with the last answer (a refused key); both are said, not retried at once.
local needs, failure
local attention, inflight, dirty, stopped, failed = "AWAKE", false, false, false, false
local generation, failures, relevance = 0, 0, nil
local shownTemperature
local due, awaitingClock = true, false
local refresh
local textCache, degreeCache = {}, {}
local function t(key, args)
  if args then return tos.i18n.t(key, args) end
  if not textCache[key] then textCache[key] = tos.i18n.t(key) end
  return textCache[key]
end
local function emptyArray() return tos.json.decode("[]") end
local function provider() return providers.get(tos.config.provider) end
-- Settings that change what is asked, or who is asked.
local askKeys = { "provider", "endpoint", "openmeteo_key", "weatherapi_key", "qweather_key", "qweather_host", "metno_contact" }
local function askChanged(a, b)
  for _, key in ipairs(askKeys) do if a[key] ~= b[key] then return true end end
  return false
end
-- Log lines never carry a key: whatever a message holds of one is cut out.
local function redact(message)
  message = tostring(message)
  for _, key in ipairs({ "openmeteo_key", "weatherapi_key", "qweather_key" }) do
    local secret = tos.config[key]
    if type(secret) == "string" and #secret >= 4 then
      local start, finish = message:find(secret, 1, true)
      while start do message = message:sub(1, start - 1) .. "…" .. message:sub(finish + 1); start, finish = message:find(secret, 1, true) end
    end
  end
  return message
end
-- Tile colours by condition: every one keeps white text at 4.55:1 or better and stays off the Start backdrops.
local tileColors = {
  ["clear-day"] = "#C2410C", ["partly-day"] = "#B45309", ["clear-night"] = "#6D28D9", ["partly-night"] = "#5B21B6",
  cloud = "#475569", fog = "#0E7490", rain = "#1D4ED8", shower = "#1D4ED8", snow = "#0369A1", thunder = "#86198F",
}
local function round(value) return value < 0 and math.ceil(value - .5) or math.floor(value + .5) end
local function degrees(value)
  local rounded = round(tos.units.temperature(value))
  local key = tostring(rounded) .. tos.units.get().temperature
  if not degreeCache[key] then degreeCache[key] = t("temperature", { value = rounded }) end
  return degreeCache[key]
end
local function expired(now)
  return raw and now and raw.fetchedAt and now - raw.fetchedAt > tos.config.stale_after * 60000
end
local function interval() return tonumber(tos.config.interval) * 60 end
local function ours() return raw and raw.provider == provider().id end
local function old(now)
  return not ours() or not forecast.same(raw.place, tos.location.get()) or failed
    or (now and raw.fetchedAt and (now < raw.fetchedAt or now - raw.fetchedAt >= interval() * 1000))
end
local function render()
  local now, place = tos.time.now(), tos.location.get()
  local units = tos.units.get()
  local state = { temperature = "—", summary = t("waiting"), facts = emptyArray(), location = place.name,
    status = t("waiting"), stale = true, hours = emptyArray(), hourNow = 0, days = emptyArray(), dayNow = 0,
    rangeMin = "", rangeMax = "", todayLow = "", todayHigh = "", nowValue = "",
    icon = "unknown", mood = "#94a7cb", tileColor = "#475569", tileHumidity = "—", tileWind = "—", tileRain = "—", feelsValue = "—",
    tileWindLabel = t("tile.wind", { unit = t("unit." .. units.wind) }),
    source = provider().name }
  local nextRelevance = .3
  if not ours() then raw = nil end
  if raw then
    local weather, current = raw.weather, raw.weather.current
    local icon, key, mood, precipitation = condition(current.weather_code, current.is_day == 1)
    local same = forecast.same(raw.place, place)
    local offset = weather.utc_offset_seconds
    local reference = now and now / 1000 or current.time
    local hour = math.floor((reference + offset) / 3600) * 3600 - offset
    local day = math.floor((reference + offset) / 86400)
    state.temperature, state.icon, state.mood = degrees(current.temperature_2m), icon, mood
    state.summary = t(key)
    state.tileColor = tileColors[icon] or "#475569"
    state.tileHumidity = round(current.relative_humidity_2m) .. "%"
    state.tileWind = tostring(round(tos.units.wind(current.wind_speed_10m)))
    state.feelsValue = degrees(current.apparent_temperature)
    state.location = same and place.name or raw.place.name
    -- Three readings an icon names better than a word. The words are kept as what a screen reader says.
    local windSpeed, windUnit = round(tos.units.wind(current.wind_speed_10m)), t("unit." .. units.wind)
    state.facts = {
      { icon = "thermometer", value = degrees(current.apparent_temperature),
        label = t("feels", { value = degrees(current.apparent_temperature) }) },
      { icon = "droplet", value = t("percent", { value = round(current.relative_humidity_2m) }),
        label = t("humidity", { value = round(current.relative_humidity_2m) }) },
      { icon = "wind", value = t("speed", { value = windSpeed, unit = windUnit }),
        label = t("wind", { value = windSpeed, unit = windUnit }) },
    }
    -- Whole degrees in the unit on screen: the bars end exactly where the numbers say.
    local shownNow = round(tos.units.temperature(current.temperature_2m))
    local today
    for i, timestamp in ipairs(weather.daily.time) do
      if math.floor((timestamp + offset) / 86400) >= day and #state.days < 5 then
        local dailyIcon, dailyKey = condition(weather.daily.weather_code[i], true)
        local range = t("range", { high = degrees(weather.daily.temperature_2m_max[i]), low = degrees(weather.daily.temperature_2m_min[i]) })
        local isToday = math.floor((timestamp + offset) / 86400) == day
        -- Daily boundaries use the API's fixed response offset even across DST. Format
        -- that nominal local date in UTC, rather than shifting it again through IANA.
        local chance = weather.daily.precipitation_probability_max[i]
        state.days[#state.days+1] = { title = isToday and t("today") or tos.time.format((timestamp + offset) * 1000, "@weekdayShort", "UTC"),
          -- Not drawn on the row (the icon and the chance of rain say it); a screen reader reads it.
          subtitle = t(dailyKey) .. (chance >= 20 and ("  " .. t("rain_chance", { value = round(chance) })) or ""),
          note = chance >= 20 and t("percent", { value = round(chance) }) or "",
          low = degrees(weather.daily.temperature_2m_min[i]), high = degrees(weather.daily.temperature_2m_max[i]),
          from = round(tos.units.temperature(weather.daily.temperature_2m_min[i])),
          to = round(tos.units.temperature(weather.daily.temperature_2m_max[i])),
          now = isToday and shownNow or nil, icon = dailyIcon }
        if isToday then
          state.dayNow = #state.days
          state.summary = state.summary .. "  " .. range
          state.tileRain = round(weather.daily.precipitation_probability_max[i]) .. "%"
          today = state.days[#state.days]
        end
      end
    end
    if #state.days > 0 then
      -- One scale for every row, so the bars can be compared. A calm week must not look like a big swing: never narrower
      -- than 8 degrees Celsius (14 Fahrenheit).
      local low, high = math.huge, -math.huge
      for _, row in ipairs(state.days) do low = math.min(low, row.from); high = math.max(high, row.to) end
      local least = units.temperature == "f" and 14 or 8
      if high - low < least then
        local missing = least - (high - low)
        low, high = low - math.floor(missing / 2), high + math.ceil(missing / 2)
      end
      state.rangeMin, state.rangeMax = low, high
      if today then state.todayLow, state.todayHigh, state.nowValue = today.from, today.to, shownNow end
    end
    -- The first cell is now (the current weather); then every fourth hour for most of a day, as many as the forecast has, in the
    -- unit and hour style on screen. A provider whose hours begin with the next one still gets its "now".
    local first
    for i, timestamp in ipairs(weather.hourly.time) do if timestamp >= hour then first = i; break end end
    if first then
      local function rainText(chance) return chance >= 20 and t("percent", { value = round(chance) }) or "" end
      state.hours[1] = { time = t("now"), icon = icon, temp = state.temperature, rain = rainText(weather.hourly.precipitation_probability[first]) }
      state.hourNow = 1
      for step = 1, 5 do
        local target, i = hour + step * 14400, nil
        for k = first, #weather.hourly.time do if weather.hourly.time[k] == target then i = k; break end end
        if not i then break end
        local daylight = not weather.hourly.is_day or weather.hourly.is_day[i] == 1
        state.hours[#state.hours+1] = {
          time = tos.time.format(target * 1000, "@hour", weather.timezone),
          icon = (condition(weather.hourly.weather_code[i], daylight)),
          temp = degrees(weather.hourly.temperature_2m[i]),
          rain = rainText(weather.hourly.precipitation_probability[i]),
        }
      end
    end
    state.stale = failed or not same or expired(now) == true or not now or not raw.fetchedAt
      or (now ~= nil and raw.fetchedAt ~= nil and now < raw.fetchedAt)
    state.status = ""
    if state.stale then
      state.status = raw.fetchedAt and t("updated", { time = tos.time.format(raw.fetchedAt, "@time", weather.timezone) }) or t("time_unknown")
      if not now then state.status = t("time_unknown")
      elseif not same then state.status = t("changing_location") .. "  " .. state.status
      elseif expired(now) then state.status = t("expired") .. "  " .. state.status
      elseif failed then state.status = t(failure or "offline") .. "  " .. state.status end
    end
    if precipitation or current.wind_speed_10m >= tos.config.high_wind
      or current.temperature_2m >= tos.config.heat or current.temperature_2m <= tos.config.cold then nextRelevance = .85
    elseif now and (reference + offset) % 86400 >= 21600 and (reference + offset) % 86400 < 32400 then nextRelevance = .5 end
  elseif needs then state.summary, state.status = t("unavailable"), t(needs)
  elseif failed then state.summary, state.status = t("unavailable"), failure and t(failure) or ""
  elseif not now then state.status = t("time_unknown") end
  state.cardInfo = state.location .. (state.status ~= "" and ("  " .. state.status) or "")
  -- Public contract weather-now/1 (ADR-027): conditions only, never the place.
  state.public = { now = { temperature = state.temperature, icon = state.icon, condition = state.summary, stale = state.stale } }
  -- Avoid writing relevance on the per-minute timestamp updates.
  if relevance ~= nextRelevance then state.relevance = nextRelevance; relevance = nextRelevance end
  tos.state.set(state)
end
local function cancelRefresh()
  if refreshTimer then tos.timer.cancel(refreshTimer); refreshTimer = nil end
end
local function schedule(seconds)
  cancelRefresh()
  if stopped then return end
  if attention == "ASLEEP" then due = due or seconds <= .05; return end
  refreshTimer = tos.timer.after(math.max(.05, seconds), function() refreshTimer = nil; refresh() end)
end
refresh = function()
  if stopped then return end
  cancelRefresh()
  if attention == "ASLEEP" then due = true; return end
  if inflight then dirty = true; return end
  local source = provider()
  local ready, reason = source.ready(tos.config)
  if not ready then
    -- Nothing to ask with: say what is missing and wait for the setting to change; no request, no retry.
    needs, failed, failure = reason, false, nil
    render()
    return
  end
  needs = nil
  local place = forecast.place(tos.location.get())
  local now = tos.time.now()
  -- A provider that names a time before which it must not be asked again (MET Norway's `Expires`) is waited for.
  if raw and ours() and forecast.same(raw.place, place) and raw.notBefore and now and now < raw.notBefore and not failed then
    schedule((raw.notBefore - now) / 1000 + 1)
    return
  end
  inflight, due, dirty = true, false, false
  local version = generation
  local ok, result, notBefore = pcall(source.fetch, place, tos.config)
  inflight = false
  if stopped then return end
  if version ~= generation then schedule(.05); return end
  if ok then
    raw = { version = 1, provider = source.id, weather = result, place = place, fetchedAt = tos.time.now(), notBefore = notBefore }
    -- Keep the raw snapshot as native JSON text. Passing hundreds of scalar values through
    -- typed JNI on armv7 wastes the script's CPU budget on both write and cold-start read.
    tos.store.set("forecast", tos.json.encode(raw))
    failures, failed, failure, awaitingClock = 0, false, nil, not raw.fetchedAt
    tos.log.info("weather refresh ok", source.id, place.latitude, place.longitude)
    -- New numbers on the Start screen: ask the OS to pulse this plugin's tiles. Never on the first load.
    local shown = degrees(result.current.temperature_2m)
    if shownTemperature and shown ~= shownTemperature then tos.tile.animate("pulse") end
    shownTemperature = shown
  else
    failures, failed = failures + 1, true
    awaitingClock = not tos.time.now()
    -- A code the page can say (a refused key, a busy server); anything else is just "offline".
    local code = type(result) == "table" and result.code or nil
    failure = (code == "bad_key" or code == "bad_contact" or code == "rate_limited") and code or nil
    tos.log.warn("weather refresh failed", source.id, redact(type(result) == "table"
      and (tostring(result.code) .. (result.status and (" HTTP " .. tostring(result.status)) or "")) or result))
  end
  render()
  if dirty then schedule(.05)
  elseif awaitingClock then schedule(tos.config.clock_retry)
  elseif ok then
    local wait = interval()
    local at = tos.time.now()
    if notBefore and at and notBefore > at + wait * 1000 then wait = (notBefore - at) / 1000 + 1 end
    schedule(wait)
  else schedule(math.min(tos.config.retry_initial * ({1,2,5,15})[math.min(failures, 4)], tos.config.retry_max)) end
end
tos.on("start", function()
  previousConfig = tos.config
  local cached = tos.store.get("forecast")
  if cached then
    local ok, value = pcall(function() return forecast.cache(type(cached) == "string" and tos.json.decode(cached) or cached) end)
    if ok then raw = value else tos.log.warn("discarded invalid weather cache") end
    -- Data of another provider is not shown as this one's.
    if raw and not ours() then raw = nil end
  end
  render()
  -- Never suspend start on network: hot replacement must finish before the first request.
  schedule(1)
  minuteTimer = tos.timer.every(60, function()
    render()
    if awaitingClock and tos.time.now() and not inflight then awaitingClock = false; schedule(.05) end
  end, { align = true })
end)
tos.on("config", function(cfg)
  local previous = previousConfig
  previousConfig = cfg
  render()
  if previous and askChanged(cfg, previous) then
    generation = generation + 1; failures = 0; failed, failure, needs = false, nil, nil
    if raw and not ours() then raw = nil end
    render(); schedule(.05)
  elseif previous and cfg.interval ~= previous.interval then
    local now = tos.time.now()
    schedule(raw and raw.fetchedAt and now and math.max(.05, interval() - (now - raw.fetchedAt) / 1000) or interval())
  end
end)
tos.on("locale", function()
  textCache, degreeCache = {}, {}
  local place = tos.location.get()
  if raw and not forecast.same(raw.place, place) then generation = generation + 1; schedule(.05) end
  render()
end)
tos.on("units", function() degreeCache = {}; render() end)
tos.on("location", function() generation = generation + 1; failures = 0; render(); schedule(.05) end)
tos.on("attention", function(level)
  local sleeping = attention == "ASLEEP"
  attention = level
  if level == "ASLEEP" then cancelRefresh()
  elseif sleeping then
    render()
    local now = tos.time.now()
    if due or awaitingClock or old(now) then schedule(.05)
    else schedule(raw and raw.fetchedAt and now and interval() - (now - raw.fetchedAt) / 1000 or interval()) end
  end
end)
tos.on("page.enter", function() render() end)
tos.on("tap", function(name) if name == "refresh" then refresh() end end)
tos.on("command", function(name) if name == "refresh" then refresh() end end)
tos.on("stop", function()
  stopped = true; cancelRefresh()
  if minuteTimer then tos.timer.cancel(minuteTimer) end
end)
