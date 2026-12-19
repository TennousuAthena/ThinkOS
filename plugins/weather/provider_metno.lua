-- MET Norway Locationforecast 2.0: no key, but its terms ask for a User-Agent that names the application and a way to reach
-- whoever runs it (`metno_contact`: an e-mail address or a web address), coordinates cut to four decimals, and no new request
-- before the `Expires` time of the last one. It gives no feels-like temperature, and a chance of rain only for the Nordic area.
local forecast, calendar = require("forecast"), require("calendar")
-- The version in the agent is the plugin's own (a test keeps it equal to the manifest's, up to the minor number).
local M = { id = "metno", name = "MET Norway", version = "0.6" }

-- Symbol codes: the part before _day / _night / _polartwilight says what the sky is doing.
local sky = {
  clearsky = 0, fair = 1, partlycloudy = 2, cloudy = 3, fog = 45,
  lightrain = 61, rain = 63, heavyrain = 65, lightrainshowers = 80, rainshowers = 81, heavyrainshowers = 82,
  lightsleet = 67, sleet = 67, heavysleet = 67, lightsleetshowers = 81, sleetshowers = 81, heavysleetshowers = 81,
  lightsnow = 71, snow = 73, heavysnow = 75, lightsnowshowers = 85, snowshowers = 85, heavysnowshowers = 86,
}
M.symbols = sky
local function symbol(text)
  if type(text) ~= "string" then return nil end
  local base, light = text:match("^(.-)_(%a+)$")
  if not base then base, light = text, nil end
  local day = light == nil and nil or light == "day"
  if base:find("thunder", 1, true) then return 95, day end
  return sky[base], day
end
-- How bad a sky is, to pick the day's face from many: thunder over snow over rain over cloud over clear.
local function severity(code)
  if code >= 95 and code <= 99 then return 6 end
  if (code >= 71 and code <= 77) or code == 85 or code == 86 then return 5 end
  if code >= 80 and code <= 82 then return 4 end
  if code >= 51 and code <= 67 then return 3 end
  if code == 45 or code == 48 then return 2 end
  if code == 3 then return 1 end
  return 0
end

function M.ready(cfg)
  local contact = cfg.metno_contact
  if type(contact) ~= "string" or #contact < 5 then return false, "need_contact" end
  return true
end

-- Australian apparent temperature (Steadman): the closest thing to "feels like" that MET's fields allow.
local function feelsLike(celsius, humidity, windMetresPerSecond)
  local vapour = humidity / 100 * 6.105 * math.exp(17.27 * celsius / (237.7 + celsius))
  return celsius + 0.33 * vapour - 0.70 * windMetresPerSecond - 4.00
end

function M.fetch(place, cfg)
  local agent = "ThinkOS-weather/" .. M.version .. " " .. cfg.metno_contact
  local url = "https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=" .. string.format("%.4f", place.latitude)
    .. "&lon=" .. string.format("%.4f", place.longitude)
  local response, err = tos.http.get(url, { headers = { ["User-Agent"] = agent } })
  -- 403 is what MET answers to an agent it will not serve.
  if response and response.status == 403 then forecast.fail("bad_contact", { status = 403 }) end
  forecast.check(response, err, false)
  local body = tos.json.decode(response.body)
  local series = type(body) == "table" and type(body.properties) == "table" and body.properties.timeseries
  assert(type(series) == "table" and #series >= 2, "unexpected forecast")
  local info = tos.tz.info(place.timezone)
  local offset = info and info.offset or 0

  local entries = {}
  for i = 1, math.min(#series, 400) do
    local entry = series[i]
    local at = calendar.parse(entry.time)
    local details = type(entry.data) == "table" and type(entry.data.instant) == "table" and entry.data.instant.details
    if at and type(details) == "table" and type(details.air_temperature) == "number" then
      entries[#entries + 1] = { at = at, data = entry.data, details = details }
    end
  end
  assert(#entries >= 2, "empty forecast")

  local first = entries[1]
  local function hourSymbol(entry)
    local block = entry.data.next_1_hours or entry.data.next_6_hours or entry.data.next_12_hours
    return block and type(block.summary) == "table" and symbol(block.summary.symbol_code) or nil
  end
  local nowCode, nowDay = hourSymbol(first)
  local wind = type(first.details.wind_speed) == "number" and first.details.wind_speed or 0
  local humidity = type(first.details.relative_humidity) == "number" and first.details.relative_humidity or 50
  local result = {
    timezone = place.timezone, utc_offset_seconds = offset,
    current = { time = first.at, temperature_2m = first.details.air_temperature,
      apparent_temperature = feelsLike(first.details.air_temperature, humidity, wind),
      relative_humidity_2m = humidity, weather_code = nowCode or 999, is_day = nowDay == false and 0 or 1,
      wind_speed_10m = wind * 3.6 },
    hourly = { time = {}, temperature_2m = {}, precipitation_probability = {}, weather_code = {}, is_day = {} },
    daily = { time = {}, weather_code = {}, temperature_2m_max = {}, temperature_2m_min = {}, precipitation_probability_max = {} },
  }
  -- Hours: only the stretch with one entry an hour (after it, entries are six hours apart).
  for i, entry in ipairs(entries) do
    if i > 1 and entry.at - entries[i - 1].at ~= 3600 then break end
    local block = entry.data.next_1_hours
    if type(block) ~= "table" then break end
    local code, day = hourSymbol(entry)
    local chance = type(block.details) == "table" and block.details.probability_of_precipitation
    local n = #result.hourly.time + 1
    result.hourly.time[n] = entry.at
    result.hourly.temperature_2m[n] = entry.details.air_temperature
    result.hourly.precipitation_probability[n] = type(chance) == "number" and chance or -1
    result.hourly.weather_code[n] = code or 999
    result.hourly.is_day[n] = day == false and 0 or 1
  end
  -- Days: gathered from every entry of a local day. Only what is still ahead is there, so today's extremes are of the rest of today.
  local days, order = {}, {}
  for _, entry in ipairs(entries) do
    local day = calendar.localDay(entry.at, offset)
    local bucket = days[day]
    if not bucket then bucket = { high = -math.huge, low = math.huge, chance = -1, best = nil, rank = -1, count = 0 }; days[day] = bucket; order[#order + 1] = day end
    bucket.count = bucket.count + 1
    local celsius = entry.details.air_temperature
    bucket.high, bucket.low = math.max(bucket.high, celsius), math.min(bucket.low, celsius)
    for _, name in ipairs({ "next_1_hours", "next_6_hours" }) do
      local block = entry.data[name]
      if type(block) == "table" and type(block.details) == "table" then
        local chance = block.details.probability_of_precipitation
        if type(chance) == "number" and chance > bucket.chance then bucket.chance = chance end
        if type(block.details.air_temperature_max) == "number" then bucket.high = math.max(bucket.high, block.details.air_temperature_max) end
        if type(block.details.air_temperature_min) == "number" then bucket.low = math.min(bucket.low, block.details.air_temperature_min) end
      end
    end
    -- The day's face comes from the daylight hours, the worst sky among them.
    local hour = ((entry.at + offset) % 86400) // 3600
    local code = hourSymbol(entry)
    if code and hour >= 6 and hour < 21 then
      local rank = severity(code)
      if rank > bucket.rank then bucket.best, bucket.rank = code, rank end
    end
  end
  for _, day in ipairs(order) do
    local bucket = days[day]
    local count = #result.daily.time
    -- A day with a single entry (the tail of the forecast) is not a day: stop there.
    if bucket.count < 2 or count >= 5 then break end
    result.daily.time[count + 1] = day * 86400 - offset
    result.daily.weather_code[count + 1] = bucket.best or 999
    result.daily.temperature_2m_max[count + 1] = bucket.high
    result.daily.temperature_2m_min[count + 1] = bucket.low
    result.daily.precipitation_probability_max[count + 1] = bucket.chance
  end
  local weather = forecast.validate(result)
  -- Nothing new before this time: MET asks that the last answer's `Expires` is waited for.
  local expires = calendar.httpDate(calendar.header(response.headers, "expires"))
  return weather, expires and expires * 1000 or nil
end
return M
