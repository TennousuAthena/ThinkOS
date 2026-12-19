-- Dates without a host call: every provider says its times as text, so they are turned into Unix seconds here.
-- Pure arithmetic on the proleptic Gregorian calendar (Hinnant's days-from-civil); no os.* and no locale.
local M = {}

local function daysFromCivil(year, month, day)
  year = month <= 2 and year - 1 or year
  local era = (year >= 0 and year or year - 399) // 400
  local yoe = year - era * 400
  local doy = (153 * (month + (month > 2 and -3 or 9)) + 2) // 5 + day - 1
  local doe = yoe * 365 + yoe // 4 - yoe // 100 + doy
  return era * 146097 + doe - 719468
end

--- Seconds since 1970-01-01 for a date and time read as if they were UTC.
function M.epoch(year, month, day, hour, minute, second)
  return daysFromCivil(year, month, day) * 86400 + (hour or 0) * 3600 + (minute or 0) * 60 + (second or 0)
end

--- `2026-12-17T10:00+08:00`, `2026-12-17T02:00:00Z`, `2026-12-17 10:00`: returns the Unix time and the offset in seconds
--- that the text carried (0 for `Z`, nil when it carried none). Nothing else is accepted.
function M.parse(text)
  if type(text) ~= "string" or #text > 40 then return nil end
  local y, mo, d, h, mi, rest = text:match("^(%d%d%d%d)%-(%d%d)%-(%d%d)[T ](%d%d):(%d%d)(.*)$")
  if not y then return nil end
  local second, tail = rest:match("^:(%d%d)%.?%d*(.*)$")
  if second then rest = tail else second = "0" end
  local offset
  if rest == "Z" then offset = 0
  elseif rest ~= "" then
    local sign, oh, om = rest:match("^([+-])(%d%d):?(%d%d)$")
    if not sign then return nil end
    offset = (tonumber(oh) * 3600 + tonumber(om) * 60) * (sign == "-" and -1 or 1)
  end
  y, mo, d, h, mi, second = tonumber(y), tonumber(mo), tonumber(d), tonumber(h), tonumber(mi), tonumber(second)
  if mo < 1 or mo > 12 or d < 1 or d > 31 or h > 23 or mi > 59 or second > 60 then return nil end
  local utc = M.epoch(y, mo, d, h, mi, second)
  return offset and utc - offset or utc, offset
end

--- `2026-12-17` as the Unix time of that day's start in a zone `offset` seconds from UTC.
function M.dayStart(text, offset)
  local y, mo, d = tostring(text):match("^(%d%d%d%d)%-(%d%d)%-(%d%d)")
  if not y then return nil end
  return M.epoch(tonumber(y), tonumber(mo), tonumber(d)) - (offset or 0)
end

--- The Unix time of the start of the local day that holds `seconds`.
function M.localDay(seconds, offset) return (seconds + offset) // 86400 end

local months = { Jan = 1, Feb = 2, Mar = 3, Apr = 4, May = 5, Jun = 6, Jul = 7, Aug = 8, Sep = 9, Oct = 10, Nov = 11, Dec = 12 }
--- `Wed, 16 Dec 2026 19:28:16 GMT`, the HTTP date of a response header, as Unix seconds (GMT only).
function M.httpDate(text)
  if type(text) ~= "string" or #text > 40 then return nil end
  local d, mon, y, h, mi, s = text:match("^%a%a%a, (%d%d) (%a%a%a) (%d%d%d%d) (%d%d):(%d%d):(%d%d) GMT$")
  if not d or not months[mon] then return nil end
  return M.epoch(tonumber(y), months[mon], tonumber(d), tonumber(h), tonumber(mi), tonumber(s))
end

--- A response header by name, whatever the case the server used.
function M.header(headers, name)
  if type(headers) ~= "table" then return nil end
  local wanted = name:lower()
  for key, value in pairs(headers) do
    if type(key) == "string" and key:lower() == wanted then return value end
  end
end

return M
