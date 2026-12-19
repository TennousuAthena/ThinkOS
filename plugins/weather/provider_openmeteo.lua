-- Open-Meteo: no key for the free service (non-commercial use); a paid key goes in the query string, as Open-Meteo asks.
local forecast = require("forecast")
local M = { id = "open-meteo", name = "Open-Meteo" }
function M.ready() return true end
function M.fetch(place, cfg)
  local url = forecast.url(cfg.endpoint, place)
  local key = cfg.openmeteo_key
  local keyed = type(key) == "string" and key ~= ""
  if keyed then url = url .. "&apikey=" .. key end
  local response, err = tos.http.get(url)
  forecast.check(response, err, keyed)
  return forecast.validate(tos.json.decode(response.body))
end
return M
