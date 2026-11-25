import json
import re
import struct
import threading
import time


class TransferMeasurements:
    def __init__(self, device, output, trace_frames=False):
        self.device = device
        self.output = output
        self.rows = []
        self.phase = None
        self.restore = None
        self.wifi_was_on = device.shell('settings', 'get', 'global', 'wifi_on').strip() == '1'
        self.before_disconnect = None
        self.package = 'moe.kiwi.thinkos'
        self.clock_dir = output / 'clock'
        self.clock_dir.mkdir(exist_ok=True)
        self.stop_clock = threading.Event()
        self.clock_thread = None
        self.captures = []
        self.clock_error = None
        self.trace_frames = trace_frames
        self.frame_stop = threading.Event()
        self.frame_thread = None
        self.frame_error = None
        self.markers = []

    def mark(self, name):
        if self.trace_frames:
            uptime = float(self.device.shell('cat', '/proc/uptime').split()[0])
            self.markers.append(dict(phase=len(self.rows)+1, event=name, uptime=uptime, wall=time.time()))
            (self.output/'markers.json').write_text(json.dumps(self.markers, indent=2))

    def frame_loop(self, path):
        try:
            with path.open('w') as output:
                while True:
                    raw = self.device.shell('dumpsys', 'gfxinfo', self.package, 'framestats')
                    for block in raw.split('---PROFILEDATA---')[1::2]:
                        print(block.strip(), file=output)
                    output.flush()
                    if self.frame_stop.wait(2): break
        except Exception as error:
            self.frame_error = error

    def end_frame_trace(self):
        if self.frame_thread:
            self.frame_stop.set()
            self.frame_thread.join()
            self.frame_thread = None
        if self.frame_error: raise self.frame_error

    def network(self):
        return next(line.strip() for line in self.device.shell('dumpsys', 'connectivity').splitlines() if 'Active default network:' in line)

    def wifi_off(self):
        if not self.wifi_was_on: raise RuntimeError('The Wi-Fi recovery test needs an active Wi-Fi connection')
        self.before_disconnect = self.device.shell('date','+%m-%d %H:%M:%S.000').strip()
        self.mark('wifi_off')
        self.device.shell('svc','wifi','disable')
        deadline = time.monotonic() + 10
        while 'none' not in self.network().lower():
            if time.monotonic() > deadline: raise RuntimeError('Wi-Fi did not disconnect')
            time.sleep(.2)
        def restore_wifi():
            self.device.shell('svc','wifi','enable')
            self.mark('wifi_enable')
        self.restore = threading.Timer(8, restore_wifi)
        self.restore.start()

    def sample(self):
        pid = self.device.shell('pidof', self.package).strip()
        ticks = self.device.shell('cat', '/proc/'+pid+'/stat').rpartition(')')[2].split()
        frames = self.device.shell('dumpsys', 'gfxinfo', self.package)
        details = self.device.debug('clock_details').split('data=',1)[-1].strip()
        return dict(t=time.monotonic(), pid=pid, cpuTicks=int(ticks[11])+int(ticks[12]),
                    frames=int(re.search(r'Total frames rendered: (\d+)',frames)[1]), slow=int(re.search(r'Janky frames: (\d+)',frames)[1]), clock=details)

    def clock_loop(self):
        try:
            while not self.stop_clock.is_set():
                start = time.time()
                second = start % 60
                if 3.2 < second < 57.0:
                    self.stop_clock.wait(min(0.5, 57.0 - second))
                    continue
                image = self.device.adb('exec-out', 'screencap', '-p')
                end = time.time()
                name = f'{len(self.captures):04d}.png'
                (self.clock_dir / name).write_bytes(image)
                self.captures.append(dict(file=name, start=start, end=end))
                self.stop_clock.wait(0.08)
        except Exception as error:
            self.clock_error = error

    def start(self):
        if self.clock_thread is None:
            self.clock_thread = threading.Thread(target=self.clock_loop)
            self.clock_thread.start()
        self.device.debug('page',value='clock.face'); self.device.debug('hold_attention',value='AMBIENT')
        time.sleep(1)
        self.begin_phase()

    def begin_phase(self):
        self.device.shell('dumpsys','gfxinfo',self.package,'reset');self.device.debug('clock_reset')
        self.phase=self.sample(); self.phase['wall']=time.time()
        if self.trace_frames:
            self.mark('start')
            self.frame_stop.clear()
            self.frame_thread = threading.Thread(target=self.frame_loop, args=(self.output/f'frames-{len(self.rows)+1}.csv',))
            self.frame_thread.start()

    def outage_control(self):
        self.start()
        time.sleep((22.4 - time.time() % 60) % 60)
        self.begin_phase()
        started = time.monotonic()
        time.sleep(8)
        self.wifi_off()
        time.sleep(max(0, 42.26 - (time.monotonic() - started)))
        self.stop('wifi_only')

    def stop(self, name='upload'):
        if self.phase is None: return
        end=self.sample();end['wall']=time.time();start=self.phase; self.phase=None
        self.mark('end')
        self.end_frame_trace()
        hz=dict(struct.iter_unpack('<II',self.device.adb('exec-out','cat','/proc/self/auxv')))[17]
        row=dict(phase=name, start=start, end=end, seconds=end['t']-start['t'], frames=end['frames']-start['frames'],jank=end['slow']-start['slow'],cpuOneCorePercent=100*(end['cpuTicks']-start['cpuTicks'])/hz/(end['t']-start['t']))
        self.rows.append(row); (self.output/'transfer-device-metrics.json').write_text(json.dumps(self.rows,ensure_ascii=False,indent=2)+'\n')
        if name == 'upload':
            self.begin_phase()
            time.sleep(row['seconds'])
            self.stop('baseline')

    def close(self):
        self.stop_clock.set()
        self.end_frame_trace()
        if self.clock_thread: self.clock_thread.join(15)
        (self.output/'clock.json').write_text(json.dumps(self.captures,indent=2)+'\n')
        if not self.before_disconnect: return
        if self.restore: self.restore.join(10)
        self.device.shell('svc','wifi','enable')
        until=time.monotonic()+30
        while 'none' in self.network().lower() and time.monotonic()<until: time.sleep(.3)
        self.device.shell('am','force-stop',self.package)
        self.device.shell('am','start','-W','-n',self.package+'/.MainActivity')
        current=self.device.shell('pidof',self.package).strip()
        until=time.monotonic()+100
        while time.monotonic()<until:
            lines=self.device.adb('logcat','-d','--pid='+current,'-s','ThinkOS:I').decode(errors='replace')
            readings=re.findall(r'time sync: .*?system-offset=(-?\d+)ms rtt=(\d+)ms corrected-by=(-?\d+)ms',lines)
            default=self.network()
            if 'none' not in default.lower() and readings:
                (self.output/'wifi-after-throughput.json').write_text(json.dumps(dict(network=default, pid=current, wifi=self.device.shell('settings','get','global','wifi_on').strip(),offsetMs=int(readings[-1][0]),rttMs=int(readings[-1][1])),indent=2)+'\n')
                if self.clock_error: raise self.clock_error
                return
            time.sleep(1)
        raise RuntimeError('Fresh time synchronization after Wi-Fi recovery is not yet verified')
