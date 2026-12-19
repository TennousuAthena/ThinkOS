import json
import subprocess
import tempfile
import time
from pathlib import Path

from device_app_files import read_app_file
from ui_walkthrough import broadcast_json


ROOT = Path(__file__).resolve().parents[2]
APP = 'moe.kiwi.thinkos'


class DeckExercise:
    def __init__(self, device, output, tree, tap, fault=False):
        self.device, self.output, self.tree, self.tap = device, output, tree, tap
        self.plugin = 'link-deck-acceptance'
        self.added = False
        self.output.mkdir(parents=True, exist_ok=True)
        if read_app_file(device.serial, 'files/deck.json') is not None:
            raise RuntimeError('Reference already has a layout override')
        roots = device.shell('run-as', APP, 'ls', 'files/dev-plugins').splitlines()
        if any(self.plugin in name for name in roots):
            raise RuntimeError('Test plugin already exists')
        self.before = broadcast_json(device, 'ui_state')
        self.trace = []
        self.trace_file = output / ('device-fault-navigation.json' if fault else 'device-navigation.json')
        self.mode_before = None

    def wait(self, expected, timeout=12):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            current = broadcast_json(self.device, 'stage_state')
            if current.get('page') == expected and current.get('settled'):
                return current
            time.sleep(.35 if timeout < 30 else 1)
        raise RuntimeError(f'Expected {expected}; observed {current.get("page")}')

    def reset_row(self):
        self.device.debug('hold_attention', value='ENGAGED')
        self.device.debug('page', value='home.main')
        self.device.debug('settings', value='system')
        self.tap('系统')
        label = '恢复默认布局'
        for _ in range(8):
            if any(label in (node.get('text'), node.get('content-desc')) for node in self.tree().iter('node')):
                self.tap(label)
                break
            self.device.shell('input', 'swipe', 520, 1050, 520, 370, 350)
        else:
            raise RuntimeError('Local restore action missing')
        self.device.screenshot(self.output / 'native-reset-confirm.png')
        from device_hierarchy import node_bounds
        for node in self.tree().iter('node'):
            if node.get('resource-id') == 'android:id/button1' or node.get('text') in ('确定', '确认', '恢复'):
                x1,y1,x2,y2 = node_bounds(node); self.device.tap((x1+x2)//2,(y1+y2)//2); break
        else:
            raise RuntimeError('Confirmation control missing')
        end = time.monotonic()+5
        while read_app_file(self.device.serial, 'files/deck.json') is not None:
            if time.monotonic()>end: raise RuntimeError('Confirmed reset did not remove deck.json')
            time.sleep(.2)

    def fixture(self, add):
        script = ['python3','-I',str(ROOT/'tools/plugin_push.py'),'--serial',self.device.serial]
        if add:
            with tempfile.TemporaryDirectory(dir=self.output) as tmp:
                path = Path(tmp)
                (path/'manifest.json').write_text(json.dumps(dict(id=self.plugin,version='1.0.0',name='布局验收',api=1,
                    pages=[dict(id='main',title='布局验收',view='views/main.json',roles=['ambient'])])))
                (path/'views').mkdir()
                (path/'views/main.json').write_text(json.dumps(dict(layout='focus', slots=dict(hero=dict(type='clock')))))
                self.added=True
                subprocess.run(script+[str(path)],check=True)
        elif self.added:
            subprocess.run(script+['--remove',self.plugin],check=True)
            self.added=False

    def run(self, action):
        verb, _, value = action.partition(' ')
        device = self.device
        if verb == 'install': self.fixture(True)
        elif verb == 'uninstall': self.fixture(False)
        elif verb == 'modeBaseline':
            saved = broadcast_json(device, 'mode_state')
            if saved['manual'] is not None or saved['mode'] != 'day': raise RuntimeError('Mode acceptance needs the reference automatic day mode')
            self.mode_before = saved
            (self.output/'mode-before.json').write_text(json.dumps(saved,indent=2)+'\n')
            device.debug('hold_attention')
        elif verb == 'modeCheck':
            mode = broadcast_json(device,'mode_state')
            if mode['mode'] != value or (value == 'day' and mode['manual'] is not None): raise RuntimeError('Mode mismatch')
            (self.output/('mode-'+value+'.json')).write_text(json.dumps(mode,indent=2)+'\n')
        elif verb == 'damage':
            supplied = json.loads(read_app_file(device.serial, 'files/deck.json'))
            if supplied != {'hidden':['tiles.apps']}: raise RuntimeError('Layout is not the test-owned fixture')
            previous = device.shell('pidof',APP).strip()
            device.shell('am','force-stop',APP)
            device.shell('run-as',APP,'sh','-c','printf %s invalid-json > files/deck.json')
            device.shell('am','start','-W','-n',APP+'/.MainActivity')
            self.wait('home.main')
            current = device.shell('pidof',APP).strip()
            if not current or current == previous: raise RuntimeError('No fresh process')
            (self.output/'damaged-restart.json').write_text(json.dumps(dict(restarted=True,page='home.main'))+'\n')
            time.sleep(2)
        elif verb == 'reset': self.reset_row()
        elif verb == 'safe': device.debug('preview_safe_mode',value=value)
        elif verb == 'attention': device.debug('hold_attention',value=value)
        elif verb == 'theme': device.debug('theme',**({'value':value} if value else {}))
        elif verb == 'open': device.debug('page',value=value); self.wait(value)
        elif verb in ('home','swipe'):
            stage=broadcast_json(device,'stage_state'); w,h=stage['width'],stage['height']
            if verb=='home': device.shell('input','keyevent','KEYCODE_HOME')
            else: device.shell('input','swipe',int(w*.82),int(h*.51),int(w*.15),int(h*.51),300)
            self.wait(value)
        elif verb == 'wait': self.wait(value,420)
        elif verb == 'shot': device.screenshot(self.output / (value+'.png'))
        else: raise RuntimeError('Unknown deck exercise '+verb)
        stage=broadcast_json(device,'stage_state')
        self.trace.append(dict(action=action,page=stage['page'],next=stage.get('nextPage'),attention=stage['attention']))
        self.trace_file.write_text(json.dumps(self.trace,ensure_ascii=False,indent=2)+'\n')
        print('DEVICE',action,stage['page'],stage['attention'],flush=True)
        return 'ok'

    def close(self):
        if self.mode_before is not None and broadcast_json(self.device, 'mode_state')['manual'] is not None:
            self.device.debug('mode')
            if broadcast_json(self.device,'mode_state')['manual'] is not None: raise RuntimeError('Automatic mode did not return')
        self.fixture(False)
        self.device.debug('preview_safe_mode',value=str(self.before['safeMode']).lower())
        self.device.debug('theme',**({'value':self.before['theme']} if self.before['theme'] else {}))
        if read_app_file(self.device.serial,'files/deck.json') is not None: self.reset_row()
