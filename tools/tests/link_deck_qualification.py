import argparse
import json
import os
from pathlib import Path
import re
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT/'tools'))
from device_app_files import read_app_file
from media_device import Device
from ui_walkthrough import broadcast_json


APP = 'moe.kiwi.thinkos'


def wait_value(read, timeout):
    end = time.monotonic() + timeout
    while True:
        value = read()
        if value: return value
        if time.monotonic() >= end: raise RuntimeError('Device observation timed out')
        time.sleep(.5)


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--serial',required=True);parser.add_argument('--output',required=True,type=Path);args=parser.parse_args()
    os.environ['ADB_MDNS']='0';device=Device(args.serial);out=args.output;out.mkdir(parents=True,exist_ok=True)
    def save(name,data): (out/name).write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n')
    def pid(): return device.shell('pidof',APP).strip()
    def wifi(): return device.shell('settings','get','global','wifi_on').strip()
    def network(): return re.search(r'Active default network: (\S+)',device.shell('dumpsys','connectivity'))[1]
    def controls():
        prefs=json.loads(read_app_file(args.serial,'files/settings/local.json') or b'{}').get('system',{})
        return dict(wifi=wifi(),musicVolume=device.media_volume(),deckFile=read_app_file(args.serial,'files/deck.json') is not None,
            linkSettings={k:prefs[k] for k in ('link.enabled','link.port') if k in prefs},ui=broadcast_json(device,'ui_state'))
    before=controls();save('before.json',before)
    assert before['wifi']=='1' and network()!='none' and not before['deckFile'] and not before['linkSettings'].get('link.enabled',False)
    assert all(before['ui'][key] is None for key in ('attention','theme','presence','lux'))
    with device.muted_media():
        last_pid=pid();marker=device.shell('date','+%s').strip()
        def logs(tag): return device.adb('logcat','-d','-v','epoch','-T',marker+'.000','-s',tag+':I').decode(errors='replace')
        try:
            device.shell('svc','wifi','disable');wait_value(lambda:wifi()=='0' and network()=='none',18)
            device.shell('am','force-stop',APP)
            launch=device.shell('am','start','-W','-n',APP+'/.MainActivity');(out/'offline-launch.txt').write_text(launch)
            pattern=r'Fully drawn moe\.kiwi\.thinkos/\.MainActivity: \+(?:(\d+)s)?(\d+)ms'
            timing=wait_value(lambda:re.findall(pattern,logs('ActivityManager')),22)[-1]
            fully=int(timing[0] or 0)*1000+int(timing[1]);total=int(re.search(r'TotalTime:\s*(\d+)',launch)[1])
            assert pid() and pid()!=last_pid
            save('offline.json',dict(totalMs=total,fullyDrawnMs=fully,defaultNetwork=network(),passUnder5s=fully<5000)); print('offline fully drawn',fully,flush=True)
        finally:
            device.shell('svc','wifi','enable');wait_value(lambda:wifi()=='1' and network()!='none',45)
        sync=wait_value(lambda:[line for line in logs('ThinkOS').splitlines() if 'time sync:' in line and 'corrected-by=' in line and pid() in line],180)[-1]
        save('clock.json',dict(defaultNetwork=network(),sync=sync.split('time sync:')[-1].strip()));print('Wi-Fi and clock restored',flush=True)
        held=False
        try:
            device.debug('hold_attention',value='AMBIENT');held=True
            wait_value(lambda:broadcast_json(device,'stage_state').get('attention')=='AMBIENT',12)
            first=broadcast_json(device,'stage_state');measure_pid=pid();device.shell('dumpsys','gfxinfo',APP,'reset');start=time.monotonic();end=start+600
            while time.monotonic()<end:
                time.sleep(min(30,max(0,end-time.monotonic())))
            elapsed=time.monotonic()-start
            dump=device.shell('dumpsys','gfxinfo',APP);(out/'standby-gfxinfo.txt').write_text(dump)
            frames=int(re.search(r'Total frames rendered: (\d+)',dump)[1]);janky=int(re.search(r'Janky frames: (\d+)',dump)[1]);last=broadcast_json(device,'stage_state')
            assert pid()==measure_pid and frames>0 and last['attention']=='AMBIENT'
            save('standby.json',dict(seconds=elapsed,frames=frames,janky=janky,percent=round(100*janky/frames,3),first=first['page'],last=last['page'],sameProcess=True));print('standby',janky,'/',frames,flush=True)
        finally:
            if held: device.debug('hold_attention');device.debug('page',value=before['ui']['page'])
    after=controls();save('after.json',after)
    assert before['linkSettings']==after['linkSettings'] and before['wifi']==after['wifi'] and before['musicVolume']==after['musicVolume'] and not after['deckFile']
    assert not device.media_session_playing()


if __name__=='__main__': main()
