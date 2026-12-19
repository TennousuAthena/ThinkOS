-- The registry of sources of weather. Each one turns its own answer into the one shape forecast.validate accepts.
local list = { require("provider_openmeteo"), require("provider_weatherapi"), require("provider_qweather"), require("provider_metno") }
local byId = {}
for _, provider in ipairs(list) do byId[provider.id] = provider end
return { list = list, get = function(id) return byId[id] or byId["open-meteo"] end }
