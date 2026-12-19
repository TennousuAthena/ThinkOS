local json = _json
local sample_json = fixture_file("forecast.json")
local sample, manifest, strings = json.decode(sample_json), json.decode(plugin_file("manifest.json")), json.decode(plugin_file("i18n/en.json"))
-- Modules are the plugin's own files, loaded by name as the runtime does; `fresh` drops what was loaded (a module keeps state).
local loaded = {}
local function module(name)
  if not loaded[name] then loaded[name] = assert(load(plugin_file(name .. ".lua"), name, "t"))() end
  return loaded[name]
end
local function fresh() loaded = {} end
local model = module("forecast")
local codes = module("codes")
local function clone(value) return json.decode(json.encode(value)) end
local function test(name, fn) test_begin(); fn(); test_end(name) end
local function new(opts)
  opts = opts or {}
  local env = { animations = {}, handlers = {}, timers = {}, state = {}, requests = {}, options = {}, logs = {}, writes = {}, serial = 0,
    now = sample.current.time * 1000,
    place = {name="Hong Kong",latitude=22.3,longitude=114.2,timezone="Asia/Hong_Kong"}, clock = 0,
    units = {system="metric",temperature="c",wind="kmh"} }
  local cfg = {}; for key, field in pairs(manifest.settings) do cfg[key] = field.default end
  for key, value in pairs(opts.config or {}) do cfg[key] = value end
  env.config = cfg
  if opts.noTime then env.now = false end
  local function translate(key, args)
    local value = strings[key] or key
    return (value:gsub("{([%w_]+)}", function(k) return tostring(args[k]) end))
  end
  env.response = function() return {status=200,body=sample_json} end
  tos = {
    config = cfg, json = json,
    on = function(name, fn) env.handlers[name] = fn end,
    state = {set=function(value) for k,v in pairs(value) do env.state[k]=v end end},
    tile = {animate=function(name) env.animations[#env.animations+1]=name; return true end},
    store = {get=function() return opts.cache end,set=function(key,value) env.writes[#env.writes+1]=clone(value) end},
    location = {get=function() return clone(env.place) end},
    tz = {info=function(id) return {id=id,offset=({["Asia/Hong_Kong"]=28800,["America/New_York"]=-18000,["Asia/Kathmandu"]=20700})[id] or 0} end},
    units = {
      get=function() return {system=env.units.system,temperature=env.units.temperature,wind=env.units.wind} end,
      temperature=function(c) return env.units.temperature=="f" and c*1.8+32 or c end,
      wind=function(kmh) return ({kmh=kmh,ms=kmh/3.6,mph=kmh*.621371192,kn=kmh*.539956803})[env.units.wind] end,
    },
    time = {now=function() return env.now or nil end,format=function(ms,fmt,tz)
      assert(tz == "Asia/Hong_Kong" or tz == "Asia/Kathmandu" or tz == "America/New_York" or tz == "UTC")
      assert(fmt == "@time" or fmt == "@weekday" or fmt == "@weekdayShort" or fmt == "@hour")
      return fmt .. ":" .. tostring(ms)
    end},
    i18n = {t=function(key,args) return translate(key,args or {}) end},
    http = {get=function(url,options)
      env.requests[#env.requests+1]=url; env.options[#env.requests]=options
      if env.respond then return env.respond(url,options) end
      if env.pause then coroutine.yield("http") end
      return env.response()
    end},
    log = {info=function(...) env.logs[#env.logs+1]=table.concat({...}," ") end,
      warn=function(...) local parts={} for i,v in ipairs({...}) do parts[i]=tostring(v) end env.logs[#env.logs+1]=table.concat(parts," ") end},
    timer = {
      after=function(delay,fn) env.serial=env.serial+1;env.timers[env.serial]={at=env.clock+delay,fn=fn};return env.serial end,
      every=function(delay,fn,options) assert(delay==60 and options.align);env.minute=fn;return -1 end,
      cancel=function(id) env.timers[id]=nil end,
    },
  }
  fresh(); loaded.forecast = model
  require = module
  -- Settings change as they do on the device: a new table, handed to the plugin with the event.
  function env.set(changes)
    local value = {}
    for key, setting in pairs(tos.config) do value[key] = setting end
    for key, setting in pairs(changes) do value[key] = setting end
    tos.config = value; env.config = value
    return assert(env.handlers.config,"config")(value)
  end
  function env.emit(name,...)
    return assert(env.handlers[name],name)(...)
  end
  function env.next()
    local first,id
    for key,timer in pairs(env.timers) do if not first or timer.at<first.at then first,id=timer,key end end
    assert(first,"no scheduled retry");env.timers[id]=nil;env.clock=first.at;return first.fn
  end
  function env.delay()
    local nextTime
    for _,timer in pairs(env.timers) do nextTime=math.min(nextTime or math.huge,timer.at) end
    return nextTime and nextTime-env.clock
  end
  assert(load(plugin_file("main.lua"),"weather.main","t"))()
  env.emit("start")
  return env
end
test("start publishes immediately; network deferred; bounded full forecast", function()
  local e=new();assert(#e.requests==0 and e.state.temperature=="—" and e.delay()==1)
  e.next()();assert(#e.requests==1 and e.state.temperature=="23°" and #e.state.hours==6 and #e.state.days==5)
  assert(e.state.hourNow==1 and e.delay()==900 and #e.writes==1 and not e.state.stale)
  assert(e.requests[1]:find("temperature_unit=celsius",1,true) and e.requests[1]:find("timeformat=unixtime",1,true))
  assert(e.requests[1]:find("&hourly=temperature_2m,precipitation_probability,weather_code,is_day",1,true))
end)
test("unit, language and minute changes only render; relevance remains stable", function()
  local e=new();e.next()();local count=#e.requests
  e.units={system="imperial",temperature="f",wind="mph"};e.emit("units")
  assert(e.state.temperature=="74°" and e.state.facts[3].value=="8 mph" and e.state.facts[3].label:find("8 mph",1,true))
  e.units={system="metric",temperature="c",wind="kn"};e.emit("units")
  assert(e.state.temperature=="23°" and e.state.facts[3].value:find("kn",1,true) and e.state.facts[3].label:find("kn",1,true))
  e.units={system="imperial",temperature="f",wind="mph"};e.emit("units")
  local previous=e.state.relevance;e.state.relevance=nil;e.minute();e.emit("locale")
  assert(#e.requests==count and e.state.relevance==nil and previous==.3)
end)
test("fresh weather has no status or minute-old text; only meaningful precipitation appears", function()
  local e=new();e.next()()
  assert(e.state.status == "" and e.state.cardInfo == e.place.name)
  local facts, card, summary = json.encode(e.state.facts), e.state.cardInfo, e.state.summary
  e.now=e.now+60000;e.minute()
  assert(e.state.status == "" and e.state.cardInfo == card and json.encode(e.state.facts) == facts and e.state.summary == summary)
  for _,fact in ipairs(e.state.facts) do assert(not fact.value:find("\n",1,true) and not fact.label:find("\n",1,true)) end
  assert(e.state.hourlyRange == nil)
end)
test("cache starts offline immediately; timestamp and raw Celsius survive", function()
  local e=new();e.next()();local cache=e.writes[1]
  e=new({cache=cache});assert(#e.requests==0 and e.state.temperature=="23°")
  e.response=function()return nil,"offline"end;e.next()()
  assert(e.state.temperature=="23°" and e.state.stale and e.state.status:find("Offline",1,true) and #e.writes==0)
  assert(json.decode(cache).weather.current.temperature_2m==23.4)
end)
test("HTTP, timeout, non JSON and missing fields preserve complete cache", function()
  local e=new();e.next()();local cache=e.writes[1]
  local missing=clone(sample);missing.daily.temperature_2m_min[2]=json.null
  for _,response in ipairs({function()return {status=503,body="busy"}end,function()return nil,"timeout"end,
    function()return {status=200,body="<html>"}end,function()return {status=200,body=json.encode(missing)}end}) do
    e=new({cache=cache});e.response=response;e.next()()
    assert(e.state.temperature=="23°" and e.state.stale and #e.writes==0 and e.delay()==60)
  end
end)
test("backoff 1, 2, 5, 15 minutes; success resets retry cycle", function()
  local e=new();e.response=function()return {status=500}end
  for _,delay in ipairs({60,120,300,900,900}) do e.next()();assert(e.delay()==delay)end
  e.response=function()return {status=200,body=sample_json}end;e.next()();assert(e.delay()==900 and not e.state.stale)
  e.response=function()return nil,"offline"end;e.next()();assert(e.delay()==60)
end)
test("sleep stops refresh; wake and changed interval resume", function()
  local e=new();e.next()();e.emit("attention","ASLEEP");assert(e.delay()==nil)
  e.emit("attention","AWAKE");assert(#e.requests==1 and e.delay()==900)
  e.emit("attention","ASLEEP")
  e.emit("command","refresh");assert(#e.requests==1)
  e.emit("attention","AWAKE");e.next()();assert(#e.requests==2)
  e.emit("attention","ASLEEP");e.now=e.now+901000;e.emit("attention","AWAKE");e.next()();assert(#e.requests==3)
  local cfg=clone(tos.config);cfg.interval="10";tos.config=cfg;e.emit("config",cfg);assert(e.delay()==600)
end)
test("untrusted clock retries at 30s; sync pulls next minute without relative age", function()
  local e=new({noTime=true});e.response=function()return nil,"certificate date"end;e.next()()
  assert(e.delay()==30 and not e.state.status:find("ago",1,true))
  e.now=sample.current.time*1000;e.minute();assert(e.delay()>.049 and e.delay()<.051)
  e.response=function()return {status=200,body=sample_json}end;e.next()();assert(not e.state.stale)
end)
test("an inflight success during sleep stays fresh on wake", function()
  local e=new();e.pause=true;local co=coroutine.create(e.next());assert(coroutine.resume(co))
  e.emit("attention","ASLEEP");assert(coroutine.resume(co));assert(#e.writes==1 and e.delay()==nil)
  e.emit("attention","AWAKE");assert(#e.requests==1 and e.delay()==900)
end)
test("expired data and clock moving backwards never appear freshly updated", function()
  local e=new();e.next()();local original=e.state.temperature
  e.now=e.now+181*60000;e.minute();assert(e.state.stale and e.state.status:find("Data expired",1,true) and e.state.temperature==original)
  e.now=sample.current.time*1000-60000;e.minute();assert(not e.state.status:find("ago",1,true))
end)
test("location race discards late result and fetches newest coordinates", function()
  local e=new();e.pause=true;local co=coroutine.create(e.next());assert(coroutine.resume(co))
  e.place.latitude=31.2;e.place.name="Shanghai";e.emit("location");assert(coroutine.resume(co))
  assert(#e.writes==0);e.pause=false;e.next()()
  assert(#e.writes==1 and e.requests[2]:find("latitude=31.200000",1,true) and e.state.location=="Shanghai")
end)
test("inflight overlap coalesces; stop suppresses late writes", function()
  local e=new();e.pause=true;local co=coroutine.create(e.next());assert(coroutine.resume(co))
  e.emit("command","refresh");assert(#e.requests==1)
  e.emit("stop");assert(coroutine.resume(co));assert(#e.writes==0 and e.delay()==nil)
end)
test("invalid cache and malformed full arrays are rejected atomically", function()
  local e=new({cache={version=0}});assert(e.state.temperature=="—")
  for _,mutate in ipairs({function(b)b.hourly.time[2]=b.hourly.time[1]end,function(b)b.current.temperature_2m="23"end,
    function(b)b.current.is_day=.5 end,function(b)b.current.weather_code=1.5 end,function(b)b.hourly.weather_code[2]=nil end,
    function(b)b.hourly.is_day[2]=.5 end,function(b)b.hourly.is_day[2]=2 end,function(b)b.hourly.is_day[2]=nil end,function(b)b.hourly.is_day[2]="1" end,
    function(b)b.daily.temperature_2m_min[1]=40 end,function(b)b.current.wind_speed_10m=0/0 end})do
    local b=clone(sample);mutate(b);assert(not pcall(model.validate,b))
  end
end)
test("all WMO groups, night icons, hazards and unknown codes", function()
  for _,code in ipairs({0,1,2,3,45,48,51,53,55,56,57,61,63,65,66,67,71,73,75,77,80,81,82,85,86,95,96,97,99})do
    local icon,key=codes(code,true);assert(icon~="unknown" and strings[key])
  end
  assert(codes(0,false)=="clear-night" and codes(2,false)=="partly-night" and codes(999,true)=="unknown")
  local e=new();local b=clone(sample);b.current.weather_code=95;e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  assert(e.state.relevance==.85 and e.state.icon=="thunder")
end)
test("fractional time zones select local current hour and nominal local date", function()
  local e=new();local b=clone(sample);b.timezone="Asia/Kathmandu";b.utc_offset_seconds=20700
  local delta=28800-20700
  for _,kind in ipairs({"hourly","daily"})do for i,time in ipairs(b[kind].time)do b[kind].time[i]=time+delta end end
  b.current.time=b.current.time+delta;e.now=b.current.time*1000
  e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  assert(#e.state.hours==6 and e.state.hourNow==1)
  assert(e.state.days[1].title==strings.today and e.state.dayNow==1)
  assert(e.state.days[2].title=="@weekdayShort:"..tostring((b.daily.time[2]+b.utc_offset_seconds)*1000))
  assert(e.state.hourlyRange == nil) -- no redundant time range below the chart
end)
test("daily date labels retain fixed API boundaries across a DST transition", function()
  local e=new();local b=clone(sample);b.timezone="America/New_York";b.utc_offset_seconds=-14400
  for i=1,#b.daily.time do b.daily.time[i]=1793332800+(i-1)*86400 end
  for i=1,#b.hourly.time do b.hourly.time[i]=1793332800+(i-1)*3600 end
  b.current.time=1793376000;e.now=b.current.time*1000
  e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  assert(#e.state.days==5)
  for i=1,5 do
    local expected="@weekdayShort:"..tostring((1793318400+(i-1)*86400)*1000)
    assert(e.state.days[i].title==expected or (i==e.state.dayNow and e.state.days[i].title==strings.today))
  end
end)

local function rnd(value) return value < 0 and math.ceil(value - .5) or math.floor(value + .5) end
local function sampleHour() for i,time in ipairs(sample.hourly.time) do if time == sample.current.time then return i end end error("sample hour") end
test("hours: every fourth hour from now, with its weather, its temperature and only meaningful rain", function()
  local b=clone(sample);local first=sampleHour()
  b.hourly.precipitation_probability[first+4]=45;b.hourly.precipitation_probability[first+8]=19;b.hourly.precipitation_probability[first+12]=20
  local e=new();e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  local hours=e.state.hours
  assert(#hours==6 and e.state.hourNow==1)
  assert(hours[1].time==strings.now and hours[1].temp==e.state.temperature and hours[1].icon==e.state.icon)
  for step=1,5 do
    local i=first+step*4
    assert(hours[step+1].time=="@hour:"..tostring(b.hourly.time[i]*1000), "hour "..step)
    assert(hours[step+1].temp==rnd(b.hourly.temperature_2m[i]).."°")
    assert(hours[step+1].icon==codes(b.hourly.weather_code[i],b.hourly.is_day[i]==1))
  end
  assert(hours[2].rain=="45%" and hours[3].rain=="" and hours[4].rain=="20%")
  for _,hour in ipairs(hours) do assert(type(hour.rain)=="string" and hour.rain=="" or hour.rain:match("^%d+%%$")) end
end)
test("hours: night hours get night icons, and a forecast without the day flag shows day icons and is still accepted", function()
  local first=sampleHour();local b=clone(sample)
  b.hourly.weather_code[first+4]=0;b.hourly.is_day[first+4]=0;b.hourly.weather_code[first+8]=2;b.hourly.is_day[first+8]=0
  b.hourly.weather_code[first+12]=0;b.hourly.is_day[first+12]=1
  local e=new();e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  assert(e.state.hours[2].icon=="clear-night" and e.state.hours[3].icon=="partly-night" and e.state.hours[4].icon=="clear-day")
  local legacy=clone(sample);legacy.hourly.is_day=nil;legacy.hourly.weather_code[first+4]=0
  assert(pcall(model.validate,legacy))
  e=new({cache={version=1,weather=legacy,place=e.place,fetchedAt=sample.current.time*1000}})
  assert(#e.state.hours==6 and e.state.hours[2].icon=="clear-day")
end)
test("hours: the cells stop where the forecast stops, and nothing is made up before data arrives", function()
  local e=new();assert(#e.state.hours==0 and e.state.hourNow==0 and e.state.rangeMin=="" and e.state.todayLow=="" and #e.state.days==0)
  e.next()();assert(#e.state.hours==6)
  -- Time moves on while the data does not (offline): near the end of what was fetched there are fewer cells, never invented ones.
  e.now=sample.hourly.time[115]*1000;e.minute()
  assert(#e.state.hours==2 and e.state.hourNow==1 and e.state.hours[2].time=="@hour:"..tostring(sample.hourly.time[119]*1000))
  -- Past the last hour there is nothing to show, and no cell claims to be now.
  e.now=(sample.hourly.time[120]+7200)*1000;e.minute()
  assert(#e.state.hours==0 and e.state.hourNow==0)
end)
test("daily bars: one shared scale, ends that match the numbers, and a dot only for today", function()
  local e=new();e.next()();local days=e.state.days
  assert(#days==5)
  local low,high=math.huge,-math.huge
  for i,row in ipairs(days) do
    assert(row.from==rnd(sample.daily.temperature_2m_min[i]) and row.to==rnd(sample.daily.temperature_2m_max[i]))
    assert(row.low==row.from.."°" and row.high==row.to.."°" and row.from<=row.to)
    low,high=math.min(low,row.from),math.max(high,row.to)
    assert(row.trailing==nil)
  end
  assert(e.state.rangeMin<=low and e.state.rangeMax>=high and e.state.rangeMax-e.state.rangeMin>=8)
  assert(days[1].now==rnd(sample.current.temperature_2m))
  for i=2,5 do assert(days[i].now==nil) end
  assert(e.state.todayLow==days[1].from and e.state.todayHigh==days[1].to and e.state.nowValue==days[1].now)
end)
test("facts: feels-like, humidity and wind are icons with values, and keep their words for a screen reader", function()
  local e=new();e.next()();local facts=e.state.facts
  assert(#facts==3 and facts[1].icon=="thermometer" and facts[2].icon=="droplet" and facts[3].icon=="wind")
  assert(facts[1].value==rnd(sample.current.apparent_temperature).."°")
  assert(facts[2].value==rnd(sample.current.relative_humidity_2m).."%")
  assert(facts[3].value==rnd(sample.current.wind_speed_10m).." km/h")
  assert(facts[1].label:find("Feels",1,true) and facts[2].label:find("Humidity",1,true) and facts[3].label:find("Wind",1,true))
  -- no word on screen: the value alone, never "Feels 13" or "Humidity 82%"
  for _,fact in ipairs(facts) do assert(not fact.value:find("Feels",1,true) and not fact.value:find("Humidity",1,true) and not fact.value:find("Wind",1,true)) end
  assert(#new().state.facts==0 and new().state.metrics==nil)
end)
test("days: today is named, the others by short weekday, and only a real chance of rain is written", function()
  local b=clone(sample);b.daily.precipitation_probability_max[1]=60;b.daily.precipitation_probability_max[2]=19;b.daily.precipitation_probability_max[3]=20
  local e=new();e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  local days=e.state.days
  assert(e.state.dayNow==1 and days[1].title==strings.today)
  for i=2,5 do assert(days[i].title:match("^@weekdayShort:"),"day "..i) end
  assert(days[1].note=="60%" and days[2].note=="" and days[3].note=="20%")
  -- the day's weather is not on the row, but it is still said
  assert(days[1].subtitle:find("60%",1,true) and #days[1].subtitle>#days[1].note)
end)
test("daily bars: a calm week is not drawn as a big swing, in either unit", function()
  local b=clone(sample)
  for i=1,#b.daily.time do b.daily.temperature_2m_max[i]=21;b.daily.temperature_2m_min[i]=20 end
  local e=new();e.response=function()return {status=200,body=json.encode(b)}end;e.next()()
  assert(e.state.rangeMax-e.state.rangeMin==8 and e.state.rangeMin<=20 and e.state.rangeMax>=21)
  e.units={system="imperial",temperature="f",wind="mph"};e.emit("units")
  assert(e.state.rangeMax-e.state.rangeMin==14 and e.state.rangeMin<=68 and e.state.rangeMax>=70)
  assert(e.state.days[1].from==68 and e.state.days[1].to==70 and e.state.hours[1].temp==e.state.temperature)
  -- a wide week keeps its own scale, rounded out to whole degrees
  e=new();e.next()();local wide=e.state.rangeMax-e.state.rangeMin
  local lowest,highest=math.huge,-math.huge
  for _,row in ipairs(e.state.days) do lowest,highest=math.min(lowest,row.from),math.max(highest,row.to) end
  assert(wide==math.max(highest-lowest,8))
end)

-- ---- Several providers ----
local calendar = module("calendar")
local providers = module("providers")
local function answer(body, headers) return {status=200,headers=headers or {},body=type(body)=="string" and body or json.encode(body)} end
local function refused(status) return {status=status,headers={},body="{}"} end
-- What a page shows of the weather, compared between providers that were given the same weather.
local function face(e)
  local days={}
  for i,day in ipairs(e.state.days) do days[i]={day.title,day.low,day.high,day.from,day.to,day.note,day.icon} end
  return json.encode({e.state.temperature,e.state.icon,e.state.facts,e.state.hours,days,e.state.dayNow})
end

test("calendar: dates are read without a host call", function()
  assert(calendar.parse("1970-01-02T00:00Z")==86400)
  local at,offset=calendar.parse("2026-12-17T10:30:15+08:00")
  assert(at==calendar.epoch(2026,12,17,2,30,15) and offset==28800)
  local plain,none=calendar.parse("2026-12-17 10:00");assert(plain==calendar.epoch(2026,12,17,10,0,0) and none==nil)
  assert(calendar.parse("2026-12-17T10:00-05:30")==calendar.epoch(2026,12,17,15,30,0))
  assert(calendar.parse("nonsense")==nil and calendar.parse("2026-13-17T10:00Z")==nil and calendar.parse(nil)==nil and calendar.parse(("x"):rep(80))==nil)
  assert(calendar.dayStart("2026-12-17",28800)==calendar.epoch(2026,12,16,16,0,0) and calendar.dayStart("x",0)==nil)
  assert(calendar.httpDate("Wed, 16 Dec 2026 19:28:16 GMT")==calendar.epoch(2026,12,16,19,28,16) and calendar.httpDate("tomorrow")==nil)
  assert(calendar.header({Expires="x"},"expires")=="x" and calendar.header(nil,"expires")==nil)
  local edge=calendar.epoch(2026,12,16,16,0,0)
  assert(calendar.localDay(edge,28800)==calendar.localDay(edge+86399,28800) and calendar.localDay(edge-1,28800)~=calendar.localDay(edge,28800))
end)
test("providers: the registry is what the settings offer, and each one says what it lacks", function()
  local choices,ids={},{}
  for _,choice in ipairs(manifest.settings.provider.choices) do choices[#choices+1]=choice.value end
  for _,provider in ipairs(providers.list) do ids[#ids+1]=provider.id end
  assert(table.concat(choices,",")==table.concat(ids,",") and manifest.settings.provider.default=="open-meteo")
  assert(providers.get("nonsense").id=="open-meteo" and providers.get(nil).id=="open-meteo")
  assert(providers.get("open-meteo").ready({})==true)
  local ok,why=providers.get("weatherapi").ready({});assert(ok==false and why=="need_key")
  assert(providers.get("weatherapi").ready({weatherapi_key="k-123456"})==true)
  local qweather=providers.get("qweather")
  ok,why=qweather.ready({});assert(ok==false and why=="need_key")
  ok,why=qweather.ready({qweather_key="k-123456"});assert(ok==false and why=="need_host")
  -- the key goes only to QWeather's own hosts
  for _,host in ipairs({"evil.example.com","abc.qweatherapi.com.evil.com","https://abc.qweatherapi.com","abc/x.qweatherapi.com"}) do
    ok,why=qweather.ready({qweather_key="k-123456",qweather_host=host});assert(ok==false and why=="bad_host",host)
  end
  assert(qweather.ready({qweather_key="k-123456",qweather_host="abc123.qweatherapi.com"})==true)
  local metno=providers.get("metno")
  ok,why=metno.ready({});assert(ok==false and why=="need_contact")
  ok,why=metno.ready({metno_contact="ab"});assert(ok==false and why=="need_contact")
  assert(metno.ready({metno_contact="name@example.com"})==true)
  -- the agent names the plugin's own version, as far as the minor number
  assert(metno.version==manifest.version:match("^(%d+%.%d+)"))
  for key,setting in pairs(manifest.settings) do
    if key:match("_key$") then assert(setting.secret==true,key) end
    if setting.depends and setting.depends.key=="provider" then assert(setting.depends.value~=nil) end
  end
end)
test("open-meteo: a paid key goes in the query, and no log line ever carries it", function()
  local e=new{config={openmeteo_key="secret-key-123"}};e.next()()
  assert(e.requests[1]:find("&apikey=secret-key-123",1,true) and e.state.temperature=="23°")
  local plain=new();plain.next()();assert(not plain.requests[1]:find("apikey",1,true))
  local bad=new{config={openmeteo_key="secret-key-123"}}
  bad.respond=function() return refused(401) end;bad.next()()
  assert(bad.state.cardInfo:find(strings.bad_key,1,true) and bad.state.temperature=="—")
  local lost=new{config={openmeteo_key="secret-key-123"}}
  lost.respond=function(url) return nil,"cannot reach "..url end;lost.next()()
  for _,line in ipairs(bad.logs) do assert(not line:find("secret-key-123",1,true)) end
  for _,line in ipairs(lost.logs) do assert(not line:find("secret-key-123",1,true),line) end
  assert(lost.state.cardInfo:find(strings.offline,1,true) or lost.state.cardInfo:find(e.place.name,1,true))
end)
test("weatherapi: asks nothing without a key; the plan's shorter forecast is accepted and looks like the same weather", function()
  local e=new{config={provider="weatherapi"}};e.next()()
  assert(#e.requests==0 and e.state.cardInfo:find(strings.need_key,1,true) and e.state.source=="WeatherAPI.com" and e.state.temperature=="—")
  e.respond=function() return answer(fixture_file("weatherapi_forecast.json")) end
  e.set({weatherapi_key="wa-key-0001"});e.next()()
  local url=e.requests[1]
  assert(#e.requests==1 and url:find("^https://api%.weatherapi%.com/v1/forecast%.json%?key=wa%-key%-0001&q=22%.3000,114%.2000&days=5"))
  local same=new();same.next()()
  assert(#e.state.days==3 and #e.state.hours==6 and e.state.dayNow==1 and e.state.source=="WeatherAPI.com")
  -- the same weather by another provider's words is shown the same way (three days of five)
  local a,b=json.decode(face(e)),json.decode(face(same))
  assert(json.encode(a[1])==json.encode(b[1]) and json.encode(a[2])==json.encode(b[2]) and json.encode(a[3])==json.encode(b[3]) and json.encode(a[4])==json.encode(b[4]))
  for i=1,3 do assert(json.encode(a[5][i])==json.encode(b[5][i]),"day "..i) end
  assert(e.state.rangeMax-e.state.rangeMin>=8)
end)
test("weatherapi: a plan without five days is asked for three, and remembered; a refused key is said", function()
  local e=new{config={provider="weatherapi",weatherapi_key="wa-key-0001"}}
  e.respond=function(url)
    if url:find("days=5",1,true) then return {status=403,headers={},body=json.encode({error={code=2009,message="x"}})} end
    return answer(fixture_file("weatherapi_forecast.json"))
  end
  e.next()()
  assert(#e.requests==2 and e.requests[2]:find("days=3",1,true) and e.state.temperature=="23°")
  e.now=e.now+16*60000;e.next()()
  assert(#e.requests==3 and e.requests[3]:find("days=3",1,true) and not e.requests[3]:find("days=5",1,true))
  local bad=new{config={provider="weatherapi",weatherapi_key="wa-key-0001"}}
  bad.respond=function() return {status=401,headers={},body=json.encode({error={code=2006}})} end;bad.next()()
  assert(bad.state.cardInfo:find(strings.bad_key,1,true) and #bad.requests==1)
  for _,line in ipairs(bad.logs) do assert(not line:find("wa-key-0001",1,true)) end
  local busy=new{config={provider="weatherapi",weatherapi_key="wa-key-0001"}}
  busy.respond=function() return refused(429) end;busy.next()()
  assert(busy.state.cardInfo:find(strings.rate_limited,1,true))
  local odd=new{config={provider="weatherapi",weatherapi_key="wa-key-0001"}}
  odd.respond=function() return answer({location={},current={},forecast={forecastday={}}}) end;odd.next()()
  assert(odd.state.temperature=="—" and odd.delay()==60)
end)
test("qweather: needs a key and its own host; three requests with the key in a header; the same weather", function()
  local e=new{config={provider="qweather"}};e.next()()
  assert(#e.requests==0 and e.state.cardInfo:find(strings.need_key,1,true))
  e.set({qweather_key="qw-key-0001"});e.next()()
  assert(#e.requests==0 and e.state.cardInfo:find(strings.need_host,1,true))
  e.set({qweather_host="evil.example.com"});e.next()()
  assert(#e.requests==0 and e.state.cardInfo:find(strings.bad_host,1,true))
  e.respond=function(url)
    if url:find("/current/",1,true) then return answer(fixture_file("qweather_current.json")) end
    if url:find("/hourly/",1,true) then return answer(fixture_file("qweather_hourly.json")) end
    return answer(fixture_file("qweather_daily.json"))
  end
  e.set({qweather_host="abc123.qweatherapi.com"});e.next()()
  assert(#e.requests==3)
  assert(e.requests[1]=="https://abc123.qweatherapi.com/weather/v1/current/22.30/114.20?localTime=true")
  assert(e.requests[2]:find("/weather/v1/hourly/22.30/114.20",1,true) and e.requests[3]:find("/weather/v1/daily/22.30/114.20",1,true))
  for i=1,3 do assert(e.options[i].headers["X-QW-Api-Key"]=="qw-key-0001" and not e.requests[i]:find("qw-key",1,true)) end
  local same=new();same.next()()
  assert(e.state.source=="和风天气" or e.state.source==strings["provider.qweather"])
  local a,b=json.decode(face(e)),json.decode(face(same))
  assert(json.encode(a[1])==json.encode(b[1]) and json.encode(a[2])==json.encode(b[2]) and json.encode(a[3])==json.encode(b[3]))
  -- the hours the provider starts with the next one: the first cell is still now, and the rest follow every fourth hour
  assert(json.encode(a[4])==json.encode(b[4]),json.encode(a[4]).."\n"..json.encode(b[4]))
  assert(json.encode(a[5])==json.encode(b[5]) and a[6]==b[6])
  local bad=new{config={provider="qweather",qweather_key="qw-key-0001",qweather_host="abc123.qweatherapi.com"}}
  bad.respond=function() return refused(401) end;bad.next()()
  assert(bad.state.cardInfo:find(strings.bad_key,1,true) and #bad.requests==1)
  for _,line in ipairs(bad.logs) do assert(not line:find("qw-key-0001",1,true)) end
end)
test("metno: names the application and a contact, cuts the coordinates, and reads a real answer for Hong Kong", function()
  local first=calendar.parse("2026-12-16T18:00:00Z")
  -- Out of the box MET is asked with the project's own address; whoever empties it is told it is needed.
  assert(manifest.settings.metno_contact.default=="github.com/TennousuAthena/ThinkOS" and providers.get("metno").ready({metno_contact=manifest.settings.metno_contact.default})==true)
  local e=new{config={provider="metno",metno_contact=""}};e.now=(first+57*60)*1000;e.next()()
  assert(#e.requests==0 and e.state.cardInfo:find(strings.need_contact,1,true))
  local expires="Wed, 16 Dec 2026 19:28:16 GMT"
  e.respond=function() return answer(fixture_file("metno_compact.json"),{Expires=expires}) end
  e.set({metno_contact="name@example.com"});e.next()()
  assert(#e.requests==1 and e.requests[1]=="https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=22.3000&lon=114.2000")
  assert(e.options[1].headers["User-Agent"]=="ThinkOS-weather/0.6 name@example.com")
  local s=e.state
  -- 14.4 degrees, 82% humidity, 7.7 m/s: what the answer says for 18:00 UTC
  assert(s.temperature=="14°" and s.facts[2].value=="82%" and s.facts[3].value=="28 km/h" and s.source=="MET Norway")
  -- a feels-like is worked out (MET gives none), and it is colder than the air in that wind
  assert(tonumber(s.facts[1].value:match("%-?%d+"))<14)
  assert(#s.hours==6 and s.hours[1].time==strings.now and s.hourNow==1)
  assert(s.hours[2].time=="@hour:"..tostring((calendar.epoch(2026,12,17,2,0,0)-28800+8*3600)*1000-0) or s.hours[2].time:match("^@hour:%d+$"))
  -- no chance of rain is given for this part of the world: nothing is written, and no bar is made of it
  for _,hour in ipairs(s.hours) do assert(hour.rain=="") end
  assert(#s.days>=4 and #s.days<=5 and s.dayNow==1 and s.days[1].title==strings.today)
  for i,day in ipairs(s.days) do assert(day.note=="" and day.from<=day.to,"day "..i) end
  -- MET names a time before which it must not be asked again: nothing is sent before it, and the next try is just after it
  local at=calendar.httpDate(expires)*1000
  assert(e.delay()>=(at-e.now)/1000)
  local count=#e.requests;e.now=at-60000;e.minute();e.emit("tap","refresh");assert(#e.requests==count)
  e.now=at+2000;e.emit("tap","refresh");assert(#e.requests==count+1)
end)
test("metno: a refused agent is said", function()
  local e=new{config={provider="metno",metno_contact="name@example.com"}}
  e.respond=function() return refused(403) end;e.next()()
  assert(e.state.cardInfo:find(strings.bad_contact,1,true) and #e.requests==1)
  for _,line in ipairs(e.logs) do assert(not line:find("name@example.com",1,true)) end
end)
test("metno: the lack of a wind or a humidity does not break the page", function()
  -- Edited as text: decoding and encoding the whole answer again would cost more than a single event is allowed.
  local body=fixture_file("metno_compact.json"):gsub('"wind_speed":','"wind_x":'):gsub('"relative_humidity":','"humidity_x":')
  local f=new{config={provider="metno",metno_contact="name@example.com"}};f.now=(calendar.parse("2026-12-16T18:57:00Z"))*1000
  f.respond=function() return answer(body) end;f.next()()
  assert(f.state.temperature=="14°" and #f.state.facts==3)
end)
test("metno: where MET gives a chance of rain it is shown", function()
  local body=fixture_file("metno_compact.json"):gsub('"precipitation_amount":([%d%.]+)','"precipitation_amount":%1,"probability_of_precipitation":70')
  local g=new{config={provider="metno",metno_contact="name@example.com"}};g.now=(calendar.parse("2026-12-16T18:57:00Z"))*1000
  g.respond=function() return answer(body) end;g.next()()
  assert(g.state.hours[2].rain=="70%" and g.state.days[2].note=="70%")
end)
test("a change of provider shows nothing of the old one, and an old cache is Open-Meteo's", function()
  -- The plugin keeps its snapshot as JSON text.
  local function written(env,i) local value=env.writes[i or #env.writes];return type(value)=="string" and json.decode(value) or value end
  local e=new();e.next()();assert(e.state.temperature=="23°" and #e.writes==1 and written(e,1).provider=="open-meteo")
  local first=written(e,1)
  e.respond=function() return answer(fixture_file("weatherapi_forecast.json")) end
  e.set({provider="weatherapi"})
  assert(e.state.temperature=="—" and #e.state.hours==0)   -- at once: nothing of the old provider on show
  e.next()();assert(e.state.cardInfo:find(strings.need_key,1,true) and #e.requests==1)
  e.set({weatherapi_key="wa-key-0001"});e.next()()
  assert(e.state.temperature=="23°" and written(e).provider=="weatherapi")
  -- a cache written by another provider is not shown at the start; one from before there were providers is Open-Meteo's
  local legacy=clone(first);legacy.provider=nil
  local old=new{cache=legacy};assert(old.state.temperature=="23°")
  local other=new{cache=written(e)};assert(other.state.temperature=="—")
  local bad=clone(first);bad.provider="BAD NAME!"
  assert(not pcall(model.cache,bad))
end)
