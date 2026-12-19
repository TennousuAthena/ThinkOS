package moe.kiwi.thinkos.plugin

/** Small trusted adapter. Values cross JNI as typed objects; JSON runs in budgeted C. */
internal object LuaBootstrap {
    val code = """
local host, await, json, originalSetmetatable, protected = _host, _await, _json, setmetatable, pcall
_host, _await, _json = nil, nil, nil
local readonly = originalSetmetatable({}, {__mode="k"})
local originalRawset = rawset
rawset = function(t,k,v)
  if readonly[t] then error("read-only configuration") end
  return originalRawset(t,k,v)
end
setmetatable = function(t,m)
  if readonly[t] then error("read-only configuration") end
  if m == nil then return originalSetmetatable(t,nil) end
  local safe = {}
  for k,v in pairs(m) do
    if k == "__gc" or k == "__close" then error("finalizers are unavailable") end
    safe[k]=v
  end
  safe.__metatable = false
  return originalSetmetatable(t,safe)
end
getmetatable = nil
local handlers,timers={},{}
local function immutable(t)
  if type(t)~="table" then return t end
  local values={}; for k,v in pairs(t) do values[k]=immutable(v) end
  local proxy={}; readonly[proxy]=true
  return originalSetmetatable(proxy,{__index=values,__newindex=function() error("read-only configuration") end,__metatable=false,__pairs=function() local k; return function() local v; k,v=next(values,k); return k,v end,nil,nil end})
end
local function h(m) return function(...) return host(m,...) end end
local function aw(m) return function(...) return await(m,...) end end
local function nsHost(prefix,names)
  local t={}; for i=1,#names do local n=names[i]; t[n]=h(prefix..n) end; return t
end
local function nsAwait(prefix,names)
  local t={}; for i=1,#names do local n=names[i]; t[n]=aw(prefix..n) end; return t
end
local function strHost(m) return function(v) assert(type(v)=="string"); host(m,v) end end
local function strAwait(m) return function(v) assert(type(v)=="string"); return await(m,v) end end
local function boolHost(m) return function(on) host(m,on==true) end end
local function unwrapHost(m) return function(...) local r=host(m,...); if r.error then return nil,r.error end; return r.value end end
local nextTimer=0
local function timer(seconds,fn,repeating,opts)
  assert(type(fn)=="function"); nextTimer=nextTimer+1; timers[nextTimer]=fn
  host("timer.add",nextTimer,seconds,repeating,opts and opts.align==true)
  return nextTimer
end
local lazyNs={
  store=function() return nsHost("store.",{"get","set"}) end,
  time=function() return {now=h("time.now"),format=function(ms,fmt,tz) if ms==nil then return "—" end; return host("time.format",ms,fmt or "@time",tz) end} end,
  tz=function() return nsHost("tz.",{"home","info","zones"}) end,
  location=function() return {get=h("location.get")} end,
  astro=function()
    local function a(m,ms,place) local v,err=await(m,ms,place); if err then error(err) end; return v end
    return {sun=function(ms,p) return a("astro.sun",ms,p) end,moon=function(ms,p) return a("astro.moon",ms,p) end,seasons=h("astro.seasons")}
  end,
  units=function() return nsHost("units.",{"get","temperature","wind"}) end,
  timer=function() return {after=function(s,fn) return timer(s,fn,false) end,every=function(s,fn,opts) return timer(s,fn,true,opts) end,cancel=function(id) timers[id]=nil; host("timer.cancel",id) end,sleep=aw("sleep")} end,
  http=function() return {get=aw("http.get"),post=aw("http.post"),cancel=h("http.cancel")} end,
  net=function() return {resolve=aw("net.resolve")} end,
  media=function()
    local t=nsAwait("media.",{"load","probe","play","pause","toggle","next","prev","seek","volume","stop","shuffle","repeat","jump","live","audioTrack","textTrack"})
    -- `repeat` is a Lua keyword; both media["repeat"](mode) and media.repeatMode(mode) are available.
    t.repeatMode=t["repeat"]
    return t
  end,
  library=function() return {list=function(opts) local text,err=await("library.list",opts); if err then return nil,err end; return json.decode(text) end} end,
  settings=function() return {
    list=h("settings.list"),get=h("settings.get"),about=h("settings.about"),
    set=unwrapHost("settings.set"),setMany=unwrapHost("settings.setMany"),
    reset=function(scope,key) local r=host("settings.reset",scope,key); if r and r.error then return nil,r.error end end,
    open=function(scope,section) assert(type(scope)=="string"); assert(section==nil or type(section)=="string"); host("settings.open",scope,section) end,
    layoutConfigured=function() return host("settings.layoutConfigured") end,
    resetLayout=function() local result=host("settings.resetLayout"); if result==true then return true end; return nil,result end,
  } end,
  device=function() return {
    get=h("device.get"),mode=h("device.mode"),setMode=strAwait("device.setMode"),
    wifi=boolHost("device.wifi"),mute=boolHost("device.mute"),openAndroid=strHost("device.openAndroid"),
    canSetLocale=aw("device.canSetLocale"),setLocale=strAwait("device.setLocale"),
    canSetTimeZone=aw("device.canSetTimeZone"),setTimeZone=strAwait("device.setTimeZone"),
    canPowerOff=aw("device.canPowerOff"),powerOff=aw("device.powerOff"),
  } end,
  onboarding=function() return {
    status=h("onboarding.status"),open=function(mode) return host("onboarding.open",mode or "restart") end,
    practice=h("onboarding.practice"),stop=h("onboarding.stop"),
  } end,
  panel=function() return {close=function() host("panel.close") end} end,
  back=function() return {intercept=boolHost("back.intercept")} end,
  cast=function() return {status=h("cast.status")} end,
  link=function() return {
    clients=function() local value,err=await("link.clients"); if err then return nil,err end; return json.decode(value).clients end,
    setEnabled=function(value) return await("link.setEnabled",value) end,
    openPairing=function() return await("link.openPairing") end,
    remove=function(id) return await("link.remove",id) end,
  } end,
  update=function()
    local t=nsAwait("update.",{"open","check","download","install"})
    t.status=h("update.status")
    return t
  end,
  plugins=function() return {
    catalog=function(opts) return await("plugins.catalog",opts or {}) end,
    installed=h("plugins.installed"),open=aw("plugins.open"),install=aw("plugins.install"),
    update=aw("plugins.update"),uninstall=aw("plugins.uninstall"),
    setAuto=function(id,on) local r=host("plugins.setAuto",id,on==true); if r.error then return nil,r.error end; return r.value end,
  } end,
  apps=function() return {
    list=function() local text,err=await("apps.list"); if err then return nil,err end; return json.decode(text) end,
    open=strAwait("apps.open"),
  } end,
  data=function() return {get=function(alias) assert(type(alias)=="string"); local r=host("data.get",alias); if r.error then return nil,r.error end; local ok,value=protected(json.decode,r.text); if not ok then return nil,"invalid" end; return value end} end,
  command=function() return {call=function(name,args) assert(type(name)=="string"); local r=host("command.call",name,args); if r.error then return nil,r.error end; return true end} end,
  tile=function() return {animate=function(name) assert(type(name)=="string"); local r=host("tile.animate",name); if r.error then return nil,r.error end; return true end} end,
  i18n=function() return {t=h("i18n.t")} end,
  page=function() return {focus=function(page,opts) host("page.focus",page,opts and opts.live==true) end,release=function(page) host("page.release",page) end} end,
  log=function()
    local t={}
    for _,level in ipairs({"info","warn","error"}) do
      t[level]=function(...) local a={}; for i=1,select("#",...) do a[i]=tostring(select(i,...)) end; host("log",level,table.concat(a," ")) end
    end
    return t
  end,
}
tos=originalSetmetatable({
  config=immutable(host("config")),json=json,locale=h("locale"),
  on=function(name,fn) assert(type(name)=="string" and type(fn)=="function"); handlers[name]=fn end,
  state={set=function(t) assert(type(t)=="table" or type(t)=="string"); host("state.set",t) end,get=function(path) return host("state.get",path or "") end},
},{__index=function(self,k) local fn=lazyNs[k]; if fn then local v=fn(); originalRawset(self,k,v); return v end end,__metatable=false})
local modules={}
require=function(name)
  assert(type(name)=="string" and #name<=128 and name:match('^[%w_%-%.]+$') and not name:find('..',1,true),"invalid module name")
  if modules[name]~=nil then return modules[name] end
  local source=host("module",name)
  local fn,err=load(source,'@'..name,'t'); if not fn then error(err) end
  modules[name]=true
  local result=fn(); if result~=nil then modules[name]=result end
  return modules[name]
end
_dispatch=function(name,...)
  local fn=handlers[name]
  if name=="config" then local c=immutable((...)); tos.config=c; if fn then return fn(c) end; return end
  if fn then return fn(...) end
end
_timer=function(id,repeating) local fn=timers[id]; if not repeating then timers[id]=nil end; if fn then return fn() end end
""".trimIndent()
}
