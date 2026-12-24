"""Prüft den Timer-Alarm der Test-APK auf einem Android-Emulator (läuft in GitHub Actions).

Steuert die Seite über die WebView-Fernwartung (nur in Debug-APKs offen) und liest den
Zustand des Dienstes aus dumpsys. Benötigt: adb, pip-Paket websocket-client.
"""
import json, re, subprocess, sys, time, urllib.request
import websocket

PKG = 'de.krichel.espressostoppuhr'
failed = []


def sh(*a):
    r = subprocess.run(['adb', 'shell', *a], capture_output=True, text=True, timeout=60)
    return r.stdout + r.stderr


def check(name, ok, info=''):
    print('OK    ' if ok else 'FEHLER', name, info, flush=True)
    if not ok:
        failed.append(name)


def pid():
    return sh('pidof', PKG).strip()


def js(expr):
    """Ausdruck in der Seite auswerten."""
    subprocess.run(['adb', 'forward', 'tcp:9222', 'localabstract:webview_devtools_remote_' + pid()], check=True, capture_output=True)
    tabs = json.load(urllib.request.urlopen('http://127.0.0.1:9222/json', timeout=10))
    ws = websocket.create_connection(tabs[0]['webSocketDebuggerUrl'], timeout=15, suppress_origin=True)
    try:
        ws.send(json.dumps({'id': 1, 'method': 'Runtime.evaluate', 'params': {'expression': expr, 'returnByValue': True}}))
        while True:
            m = json.loads(ws.recv())
            if m.get('id') == 1:
                if 'exceptionDetails' in m['result']:
                    raise RuntimeError(m['result']['exceptionDetails'])
                return m['result']['result'].get('value')
    finally:
        ws.close()


def start_app():
    sh('am', 'start', '-W', '-n', PKG + '/.MainActivity')
    for _ in range(30):
        try:
            if js("!!document.getElementById('mode').textContent"):
                return
        except Exception:
            pass
        time.sleep(1)
    raise SystemExit('Seite nicht erreichbar')


def click(i):
    js(f"document.getElementById('{i}').click()")


def timer(pos, sec):
    suffix = '' if pos == 1 else str(pos)
    click('digits' + suffix)
    js(f"document.getElementById('tmin').value=0;document.getElementById('tsec').value={sec};document.getElementById('tok').click()")
    click(f'g{pos}')


def ringing():
    """Spielt die App gerade einen Ton auf dem Alarm-Kanal?"""
    d = sh('dumpsys', 'audio')
    uid = re.search(re.escape(PKG) + r' uid:(\d+)', sh('cmd', 'package', 'list', 'packages', '-U', PKG)).group(1)
    return any('u/pid:' + uid in l and 'state:started' in l and 'USAGE_ALARM' in l for l in d.splitlines())


def alarms():
    """Anstehende Wecker der App (jeder Eintrag einmal, Statistikteil von dumpsys zählt nicht)."""
    return len(set(re.findall(r'Alarm\{(\w+) type \d+ \w+ \d+ (?:whenElapsed \d+ )?' + re.escape(PKG) + r'\}', sh('dumpsys', 'alarm'))))


def wait(cond, sec):
    end = time.time() + sec
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.5)
    return False


def shot(name):
    with open(name, 'wb') as f:
        f.write(subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True).stdout)


for perm in ('RECORD_AUDIO', 'POST_NOTIFICATIONS'):
    sh('pm', 'grant', PKG, 'android.permission.' + perm)
sh('settings', 'put', 'secure', 'lockscreen.disabled', '0')
sh('logcat', '-c')
start_app()
time.sleep(2)
js("document.getElementById('dclose').click()")
print('Status:', js("document.getElementById('status').textContent"), '| Mikrofonfehler:', js("document.getElementById('err').textContent"))

wait(lambda: js("JSON.parse(KaffeeBridge.listRings()).length"), 60)     # frisch gestarteter Emulator liest die Töne erst ein
rings = js("JSON.parse(KaffeeBridge.listRings()).length")
if not rings:
    print(sh('logcat', '-d', '-s', 'Kaffeeuhr', 'RingtoneManager')[-3000:])
    print(sh('content', 'query', '--uri', 'content://media/internal/audio/media', '--projection', 'title:is_alarm:is_ringtone')[:800])
    print(sh('ls', '/system/media/audio', '/product/media/audio')[:500])
check('Tonliste lesbar', rings > 0, f'{rings} Töne')
js("document.getElementById('gear').click()"); time.sleep(.5)
click('ringpick'); time.sleep(1)
if rings:
    js("document.querySelector('#rlist button').click()")
    check('Ton antippen spielt Vorschau, App lebt', wait(ringing, 3) and bool(pid()), js("document.getElementById('ringname').textContent"))
click('ringdef'); time.sleep(.5); click('dclose'); time.sleep(1)

for _ in range(3):
    click('mode'); time.sleep(.3)
shot('timer.png')

# 1. Vordergrund
timer(1, 4)
check('Vordergrund: klingelt', wait(ringing, 9))
check('Vordergrund: Stopp-Knopf', js("document.getElementById('g1').textContent") == 'Stopp')
click('g1')
check('Vordergrund: Stopp beendet Ton', wait(lambda: not ringing(), 5))

# 2. Drei Timer angemeldet
timer(1, 50); timer(2, 58); timer(3, 14)
time.sleep(1)
print('\n'.join(l for l in sh('dumpsys', 'alarm').splitlines() if PKG in l)[:1500])
check('drei Wecker beim System angemeldet', alarms() == 3, f'{alarms()} gefunden')
check('Dienst läuft mit Benachrichtigung', 'isForeground=true' in sh('dumpsys', 'activity', 'services', PKG))

# 3. Andere App im Vordergrund
sh('input', 'keyevent', 'HOME'); time.sleep(1)
check('Hintergrund: klingelt', wait(ringing, 22))
time.sleep(4)
check('Hintergrund: klingelt nach 4 s immer noch', ringing())
shot('hintergrund.png')
start_app()
time.sleep(1.5)
check('App geöffnet: Stopp-Knopf bei Timer 3', js("document.getElementById('g3').textContent") == 'Stopp')
click('g3')
check('Stopp beendet Ton', wait(lambda: not ringing(), 5))
time.sleep(1)
check('übrige zwei Wecker bleiben', alarms() == 2, f'{alarms()} gefunden')

# 4. Bildschirm aus / gesperrt
sh('input', 'keyevent', 'SLEEP'); time.sleep(1)
check('Gesperrt: klingelt', wait(ringing, 50))
time.sleep(4)
check('Gesperrt: klingelt nach 4 s immer noch', ringing())
shot('gesperrt.png')
sh('input', 'keyevent', 'WAKEUP'); sh('wm', 'dismiss-keyguard'); time.sleep(1)
start_app(); time.sleep(1)
js("['g1','g2','g3'].forEach(i=>{const b=document.getElementById(i);if(b.textContent==='Stopp')b.click()})")
check('Stopp nach Sperre', wait(lambda: not ringing(), 5))

# 5. Schnelles Start/Reset (früher Absturzgefahr)
p = pid()
js("for(let i=0;i<15;i++){document.getElementById('g1').click();document.getElementById('r1').click()}")
time.sleep(12)
check('Schnelles Start/Reset ohne Absturz', pid() == p)
js("['r1','r2','r3'].forEach(i=>document.getElementById(i).click())"); time.sleep(1)
check('alles aus: keine Wecker mehr', alarms() == 0, f'{alarms()} gefunden')
check('kein gemerkter Absturz', js("KaffeeBridge.getCrash()") == '', js("KaffeeBridge.getCrash()"))
log = sh('logcat', '-d', '-s', 'AndroidRuntime:E')
check('kein Absturz im Protokoll', 'FATAL' not in log, log[-1500:] if 'FATAL' in log else '')

print('Ergebnis:', 'FEHLER: ' + ', '.join(failed) if failed else 'alles in Ordnung')
if failed:
    print(sh('dumpsys', 'alarm')[:200])
    print('\n'.join(l for l in sh('dumpsys', 'audio').splitlines() if 'USAGE_ALARM' in l)[:3000])
    print('\n'.join(l for l in sh('dumpsys', 'alarm').splitlines() if PKG in l)[:3000])
sys.exit(1 if failed else 0)
