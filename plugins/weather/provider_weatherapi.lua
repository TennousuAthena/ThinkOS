-- WeatherAPI.com: one key in the query string (the only way it takes one). The forecast of a free plan may be shorter than five days.
local forecast, calendar = require("forecast"), require("calendar")
local M = { id = "weatherapi", name = "WeatherAPI.com" }
-- WeatherAPI condition code -> the WMO code the rest of the plugin speaks.
local wmo = {
  [1000] = 0, [1003] = 2, [1006] = 3, [1009] = 3,
  [1012] = 45, [1015] = 45, [1018] = 45, [1021] = 45, [1024] = 45, [1027] = 45, [1030] = 45, [1033] = 45, [1036] = 45,
  [1039] = 45, [1042] = 45, [1045] = 45, [1048] = 45, [1135] = 45, [1147] = 48,
  [1063] = 61, [1066] = 71, [1069] = 67, [1072] = 56, [1087] = 95, [1114] = 73, [1117] = 75,
  [1150] = 51, [1153] = 53, [1168] = 56, [1171] = 57,
  [1180] = 61, [1183] = 61, [1186] = 63, [1189] = 63, [1192] = 65, [1195] = 65, [1198] = 66, [1201] = 67,
  [1204] = 67, [1207] = 67, [1210] = 71, [1213] = 71, [1216] = 73, [1219] = 73, [1222] = 75, [1225] = 75, [1237] = 77,
  [1240] = 80, [1243] = 81, [1246] = 82, [1249] = 81, [1252] = 81, [1255] = 85, [1258] = 86, [1261] = 85, [1264] = 86,
  [1273] = 95, [1276] = 95, [1279] = 95, [1282] = 95,
}
M.codes = wmo
local function code(condition)
  return type(condition) == "table" and wmo[condition.code] or 999
end
local function percent(...)
  local best = -1
  for _, value in ipairs({ ... }) do if type(value) == "number" and value > best then best = value end end
  return math.min(100, best)
end
function M.ready(cfg)
  local key = cfg.weatherapi_key
  if type(key) ~= "string" or key == "" then return false, "need_key" end
  return true
end
local days = 5
function M.fetch(place, cfg)
  local function request(count)
    local url = "https://api.weatherapi.com/v1/forecast.json?key=" .. cfg.weatherapi_key
      .. "&q=" .. string.format("%.4f,%.4f", place.latitude, place.longitude) .. "&days=" .. count .. "&aqi=no&alerts=no"
    return tos.http.get(url)
  end
  local response, err = request(days)
  -- A plan that does not include five days says so with 2009 (403); ask for the three that every plan has, and keep asking for those.
  if response and response.status == 403 and days > 3 then
    local ok, body = pcall(tos.json.decode, response.body)
    if ok and type(body) == "table" and type(body.error) == "table" and body.error.code == 2009 then
      days = 3; response, err = request(days)
    end
  end
  forecast.check(response, err, true)
  local body = tos.json.decode(response.body)
  assert(type(body) == "table" and type(body.current) == "table" and type(body.forecast) == "table" and type(body.location) == "table", "unexpected forecast")
  local list = body.forecast.forecastday
  assert(type(list) == "table" and #list >= 1 and type(list[1].hour) == "table" and #list[1].hour >= 1, "empty forecast")
  -- The zone's offset, from the first hour: its local text against its Unix time, exact to the minute.
  local first = list[1].hour[1]
  local local0 = calendar.parse(first.time)
  assert(local0 and type(first.time_epoch) == "number", "unexpected hour")
  local offset = local0 - first.time_epoch
  local current = body.current
  local result = {
    timezone = place.timezone, utc_offset_seconds = offset,
    current = { time = current.last_updated_epoch, temperature_2m = current.temp_c, apparent_temperature = current.feelslike_c,
      relative_humidity_2m = current.humidity, weather_code = code(current.condition), is_day = current.is_day,
      wind_speed_10m = current.wind_kph },
    hourly = { time = {}, temperature_2m = {}, precipitation_probability = {}, weather_code = {}, is_day = {} },
    daily = { time = {}, weather_code = {}, temperature_2m_max = {}, temperature_2m_min = {}, precipitation_probability_max = {} },
  }
  for _, day in ipairs(list) do
    assert(type(day.hour) == "table" and type(day.day) == "table", "unexpected day")
    for _, hour in ipairs(day.hour) do
      local n = #result.hourly.time + 1
      result.hourly.time[n] = hour.time_epoch
      result.hourly.temperature_2m[n] = hour.temp_c
      result.hourly.precipitation_probability[n] = percent(hour.chance_of_rain, hour.chance_of_snow)
      result.hourly.weather_code[n] = code(hour.condition)
      result.hourly.is_day[n] = hour.is_day
    end
    local n = #result.daily.time + 1
    result.daily.time[n] = calendar.dayStart(day.date, offset)
    result.daily.weather_code[n] = code(day.day.condition)
    result.daily.temperature_2m_max[n] = day.day.maxtemp_c
    result.daily.temperature_2m_min[n] = day.day.mintemp_c
    result.daily.precipitation_probability_max[n] = percent(day.day.daily_chance_of_rain, day.day.daily_chance_of_snow)
  end
  return forecast.validate(result)
end
return M
