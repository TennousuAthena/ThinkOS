-- QWeather (和风天气): a key and your own API host (`xxxxxx.qweatherapi.com`), sent in a header. Three requests: now, hours, days.
-- The key is accepted only for QWeather's own hosts, so a mistyped host cannot send it anywhere else.
local forecast, calendar = require("forecast"), require("calendar")
local M = { id = "qweather", name = "和风天气" }
-- QWeather condition code -> WMO.
local wmo = {
  [100] = 0, [150] = 0, [101] = 2, [151] = 2, [102] = 1, [152] = 1, [103] = 2, [153] = 2, [104] = 3,
  [300] = 80, [301] = 82, [302] = 95, [303] = 95, [304] = 96, [305] = 61, [306] = 63, [307] = 65, [308] = 65, [309] = 51,
  [310] = 65, [311] = 65, [312] = 65, [313] = 66, [314] = 63, [315] = 65, [316] = 65, [317] = 65, [318] = 65,
  [350] = 80, [351] = 82, [399] = 63,
  [400] = 71, [401] = 73, [402] = 75, [403] = 75, [404] = 67, [405] = 67, [406] = 81, [407] = 85, [408] = 73, [409] = 75,
  [410] = 75, [456] = 81, [457] = 85, [499] = 73,
  [500] = 45, [501] = 45, [502] = 45, [503] = 45, [504] = 45, [507] = 45, [508] = 45, [509] = 45, [510] = 45, [511] = 45,
  [512] = 45, [513] = 45, [514] = 45, [515] = 45, [900] = 0, [901] = 0,
}
M.codes = wmo
local function code(condition)
  local value = type(condition) == "table" and tonumber(condition.code)
  return value and wmo[value] or 999
end
local function value(field, default)
  if type(field) == "table" and type(field.value) == "number" then return field.value end
  return default
end
local function metresPerSecond(field)
  local speed = value(field, 0)
  local unit = type(field) == "table" and field.unit or "m/s"
  return unit == "km/h" and speed / 3.6 or speed
end
function M.ready(cfg)
  if type(cfg.qweather_key) ~= "string" or cfg.qweather_key == "" then return false, "need_key" end
  local host = cfg.qweather_host
  if type(host) ~= "string" or host == "" then return false, "need_host" end
  if not (host:match("^[%w%-]+%.qweatherapi%.com$") or host:match("^[%w%-]+%.qweather%.com$")) then return false, "bad_host" end
  return true
end
local function percent(fraction) return type(fraction) == "number" and math.floor(fraction * 100 + .5) or -1 end
function M.fetch(place, cfg)
  local base = "https://" .. cfg.qweather_host .. "/weather/v1/"
  local where = string.format("%.2f/%.2f", place.latitude, place.longitude)
  local headers = { headers = { ["X-QW-Api-Key"] = cfg.qweather_key } }
  local function get(path)
    local response, err = tos.http.get(base .. path .. where .. "?localTime=true", headers)
    forecast.check(response, err, true)
    local body = tos.json.decode(response.body)
    assert(type(body) == "table", "unexpected forecast")
    return body
  end
  local now = get("current/")
  local hours = get("hourly/")
  local days = get("daily/")
  assert(type(hours.hours) == "table" and #hours.hours >= 1 and type(days.days) == "table" and #days.days >= 1, "empty forecast")

  local at, offset = calendar.parse(now.validTime)
  assert(at, "unexpected observation time")
  offset = offset or (tos.tz.info(place.timezone) or {}).offset or 0
  -- Sunrise and sunset by day: QWeather gives no day/night flag, so the sky's light is worked out from these.
  local light = {}
  for _, day in ipairs(days.days) do
    local start = calendar.parse(day.forecastStartTime)
    local astro = type(day.astro) == "table" and day.astro or {}
    local rise, set = calendar.parse(astro.sunrise), calendar.parse(astro.sunset)
    if start and rise and set then light[calendar.localDay(start, offset)] = { rise, set } end
  end
  local function isDay(seconds)
    local span = light[calendar.localDay(seconds, offset)]
    if not span then return 1 end
    return (seconds >= span[1] and seconds < span[2]) and 1 or 0
  end
  local result = {
    timezone = place.timezone, utc_offset_seconds = offset,
    current = { time = at, temperature_2m = value(now.temperature), apparent_temperature = value(now.feelsLike, value(now.temperature)),
      relative_humidity_2m = percent(now.humidity), weather_code = code(now.condition), is_day = isDay(at),
      wind_speed_10m = metresPerSecond(type(now.wind) == "table" and now.wind.speed) * 3.6 },
    hourly = { time = {}, temperature_2m = {}, precipitation_probability = {}, weather_code = {}, is_day = {} },
    daily = { time = {}, weather_code = {}, temperature_2m_max = {}, temperature_2m_min = {}, precipitation_probability_max = {} },
  }
  for _, hour in ipairs(hours.hours) do
    local stamp = calendar.parse(hour.forecastTime)
    assert(stamp, "unexpected hour")
    local n = #result.hourly.time + 1
    result.hourly.time[n] = stamp
    result.hourly.temperature_2m[n] = value(hour.temperature)
    result.hourly.precipitation_probability[n] = percent(type(hour.precipitation) == "table" and hour.precipitation.probability)
    result.hourly.weather_code[n] = code(hour.condition)
    result.hourly.is_day[n] = isDay(stamp)
  end
  for _, day in ipairs(days.days) do
    local start = calendar.parse(day.forecastStartTime)
    assert(start, "unexpected day")
    local daytime, night = type(day.daytime) == "table" and day.daytime or {}, type(day.nighttime) == "table" and day.nighttime or {}
    local n = #result.daily.time + 1
    result.daily.time[n] = calendar.localDay(start, offset) * 86400 - offset
    result.daily.weather_code[n] = code(daytime.condition or night.condition)
    result.daily.temperature_2m_max[n] = value(day.temperatureMax, value(daytime.temperatureMax))
    result.daily.temperature_2m_min[n] = value(day.temperatureMin, value(night.temperatureMin))
    result.daily.precipitation_probability_max[n] = math.max(percent(type(daytime.precipitation) == "table" and daytime.precipitation.probability),
      percent(type(night.precipitation) == "table" and night.precipitation.probability))
  end
  return forecast.validate(result)
end
return M
