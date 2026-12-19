#!/usr/bin/env python3
"""Builds weatherapi_forecast.json and qweather_*.json from forecast.json (the Open-Meteo sample), so every provider tells the same weather.

These are NOT recorded answers. They are shaped after the vendors' published documentation (WeatherAPI.com forecast.json; QWeather
weather/v1 current, hourly and daily) so the adapters can be tested without a key. What a real account answers must still be checked
with a real key. metno_compact.json, by contrast, is a real answer of api.met.no (Locationforecast 2.0 compact, 2026-12-16,
22.2833 114.15; CC BY 4.0, MET Norway).

    python3 -I tools/tests/fixtures/weather/synthetic.py
"""
import json
from datetime import datetime, timedelta, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
base = json.loads((HERE / 'forecast.json').read_text())
OFFSET = base['utc_offset_seconds']
ZONE = timezone(timedelta(seconds=OFFSET))
HOURLY, DAILY, CURRENT = base['hourly'], base['daily'], base['current']

# WMO -> the vendors' own condition codes (the reverse of what the adapters do, for the codes this sample uses).
WEATHERAPI = {0: 1000, 1: 1003, 2: 1003, 3: 1009, 45: 1135, 48: 1147, 51: 1150, 53: 1153, 55: 1153, 61: 1183, 63: 1189, 65: 1195,
              71: 1213, 73: 1219, 75: 1225, 80: 1240, 81: 1243, 82: 1246, 95: 1276}
QWEATHER = {0: '100', 1: '102', 2: '103', 3: '104', 45: '501', 48: '501', 51: '309', 53: '309', 55: '309', 61: '305', 63: '306',
            65: '307', 71: '400', 73: '401', 75: '402', 80: '300', 81: '300', 82: '301', 95: '302'}

def local(seconds):
    return datetime.fromtimestamp(seconds, ZONE)

def stamp(seconds, seconds_too=False):
    return local(seconds).strftime('%Y-%m-%d %H:%M')

def iso(seconds):
    value = local(seconds).strftime('%Y-%m-%dT%H:%M%z')
    return value[:-2] + ':' + value[-2:]

# ---- WeatherAPI.com: three days, as a free plan gives them
hours_by_day = {}
for i, t in enumerate(HOURLY['time']):
    day = local(t).strftime('%Y-%m-%d')
    hours_by_day.setdefault(day, []).append(i)
forecastday = []
for n, (day, indexes) in enumerate(list(hours_by_day.items())[:3]):
    if len(indexes) < 24: continue
    d = n if n < len(DAILY['time']) else 0
    forecastday.append({
        'date': day, 'date_epoch': DAILY['time'][d],
        'day': {'maxtemp_c': DAILY['temperature_2m_max'][d], 'mintemp_c': DAILY['temperature_2m_min'][d],
                'daily_chance_of_rain': DAILY['precipitation_probability_max'][d], 'daily_chance_of_snow': 0,
                'condition': {'text': 'x', 'icon': '//cdn.weatherapi.com/weather/64x64/day/116.png', 'code': WEATHERAPI.get(DAILY['weather_code'][d], 1009)}},
        'hour': [{'time_epoch': HOURLY['time'][i], 'time': stamp(HOURLY['time'][i]), 'temp_c': HOURLY['temperature_2m'][i],
                  'is_day': HOURLY['is_day'][i], 'chance_of_rain': HOURLY['precipitation_probability'][i], 'chance_of_snow': 0,
                  'condition': {'text': 'x', 'icon': '', 'code': WEATHERAPI.get(HOURLY['weather_code'][i], 1009)}} for i in indexes],
    })
weatherapi = {
    'location': {'name': 'Hong Kong', 'region': 'Hong Kong', 'country': 'Hong Kong', 'lat': 22.28, 'lon': 114.15, 'tz_id': 'Asia/Hong_Kong',
                 'localtime_epoch': CURRENT['time'], 'localtime': stamp(CURRENT['time'])},
    'current': {'last_updated_epoch': CURRENT['time'], 'last_updated': stamp(CURRENT['time']), 'temp_c': CURRENT['temperature_2m'],
                'is_day': CURRENT['is_day'], 'condition': {'text': 'x', 'icon': '', 'code': WEATHERAPI.get(CURRENT['weather_code'], 1009)},
                'wind_kph': CURRENT['wind_speed_10m'], 'humidity': CURRENT['relative_humidity_2m'], 'feelslike_c': CURRENT['apparent_temperature']},
    'forecast': {'forecastday': forecastday},
}
(HERE / 'weatherapi_forecast.json').write_text(json.dumps(weatherapi, indent=1) + '\n')

# ---- QWeather v1: current, hourly (24 from the next hour), daily (5)
def code(value): return {'text': 'x', 'code': QWEATHER.get(value, '999')}
meta = {'tag': 'abc', 'attributions': ['https://developer.qweather.com/attribution.html']}
now = {'metadata': meta, 'validTime': iso(CURRENT['time']), 'condition': code(CURRENT['weather_code']),
       'temperature': {'value': CURRENT['temperature_2m'], 'unit': '°C'}, 'feelsLike': {'value': CURRENT['apparent_temperature'], 'unit': '°C'},
       'humidity': CURRENT['relative_humidity_2m'] / 100,
       'wind': {'direction': {'degree': 15, 'compass': 'nne'}, 'speed': {'value': CURRENT['wind_speed_10m'] / 3.6, 'unit': 'm/s'}, 'scale': 2}}
start = next(i for i, t in enumerate(HOURLY['time']) if t > CURRENT['time'])
hourly = {'metadata': meta, 'hours': [{'forecastTime': iso(HOURLY['time'][i]), 'condition': code(HOURLY['weather_code'][i]),
          'temperature': {'value': HOURLY['temperature_2m'][i], 'unit': '°C'},
          'precipitation': {'amount': {'value': 0, 'unit': 'mm'}, 'type': 'rain', 'probability': HOURLY['precipitation_probability'][i] / 100}}
          for i in range(start, start + 24)]}
daily = {'metadata': meta, 'days': []}
for d in range(5):
    midnight = DAILY['time'][d]
    daily['days'].append({
        'forecastStartTime': iso(midnight), 'forecastEndTime': iso(midnight + 86400),
        'astro': {'sunrise': iso(midnight + 6 * 3600 + 55 * 60), 'sunset': iso(midnight + 17 * 3600 + 40 * 60)},
        'temperatureMax': {'value': DAILY['temperature_2m_max'][d], 'unit': '°C'}, 'temperatureMin': {'value': DAILY['temperature_2m_min'][d], 'unit': '°C'},
        'daytime': {'condition': code(DAILY['weather_code'][d]), 'temperatureMax': {'value': DAILY['temperature_2m_max'][d], 'unit': '°C'},
                    'precipitation': {'probability': DAILY['precipitation_probability_max'][d] / 100, 'type': 'rain'}},
        'nighttime': {'condition': code(DAILY['weather_code'][d]), 'temperatureMin': {'value': DAILY['temperature_2m_min'][d], 'unit': '°C'},
                      'precipitation': {'probability': 0.1, 'type': 'rain'}}})
for name, value in (('current', now), ('hourly', hourly), ('daily', daily)):
    (HERE / ('qweather_%s.json' % name)).write_text(json.dumps(value, indent=1, ensure_ascii=False) + '\n')
print('written')
