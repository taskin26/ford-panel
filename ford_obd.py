"""Ford OBD-II modulu - Torque gibi dogrudan Bluetooth socket
rfcomm KULLANMAZ, /dev/rfcomm0 KULLANMAZ, pyserial KULLANMAZ.
Soket ASLA kapatilmaz (PID basarisiz olsa bile). Sadece OS hatasi gelirse kapatir.
ATZ sadece ILK baglantiada gonderilir, tekrar baglanmada GONDERMEZ.
"""
import socket,threading,time,os

_SOK=None
_KILIT=threading.Lock()
_VERI={'rpm':0,'hiz':0,'sicaklik':0,'yakit':0,'motor_yuk':0,'voltaj':0,'basinc':0,'bagli':False,'protokol':'','hata_kodlari':[]}
_MAC='AA:BB:CC:11:22:33'
_KANAL=1
_ATZ_GONDERILDI=False

def _gonder(cmd):
    global _SOK
    if not _SOK:return None
    try:
        _SOK.send((cmd+'\r').encode())
        buf=b''
        t0=time.time()
        while time.time()-t0<4:
            try:
                d=_SOK.recv(1024)
                if d:
                    buf+=d
                    if b'>' in buf:break
            except socket.timeout:
                if buf:break
            except OSError as e:
                print(f'  [OBD] recv hata: {e}')
                return None
        return buf.decode('ascii','ignore').strip()
    except OSError as e:
        print(f'  [OBD] send hata: {e}')
        return None

def _pid_oku(pid):
    cevap=_gonder(pid)
    if cevap is None:return None
    if not cevap or 'NO DATA' in cevap or 'ERROR' in cevap or 'UNABLE' in cevap:
        return []
    for s in cevap.replace('>','').strip().split('\r'):
        s=s.strip()
        p=s.split()
        if len(p)>=3 and p[0]=='41':
            try:return[int(x,16)for x in p[1:]]
            except:continue
    return []

def _sok_kapat():
    global _SOK
    try:
        if _SOK:_SOK.close()
    except:pass
    _SOK=None

def baglan():
    global _SOK,_ATZ_GONDERILDI
    try:
        s=socket.socket(socket.AF_BLUETOOTH,socket.SOCK_STREAM,socket.BTPROTO_RFCOMM)
        s.settimeout(10)
        s.connect((_MAC,_KANAL))
        s.settimeout(4)  # recv/send timeout - bir kere ayarla
        _SOK=s
        print('  [OBD] Socket baglandi')
        time.sleep(0.5)
        if not _ATZ_GONDERILDI:
            _SOK.send(b'ATZ\r')
            time.sleep(2)
            try:_SOK.recv(4096)
            except:pass
            _ATZ_GONDERILDI=True
            print('  [OBD] ATZ gonderildi (tek sefer)')
        _gonder('ATE0')
        time.sleep(0.3)
        _gonder('ATL0')
        time.sleep(0.3)
        _gonder('ATS0')
        time.sleep(0.3)
        _gonder('ATH0')
        time.sleep(0.3)
        _gonder('ATAT2')
        time.sleep(0.3)
        _gonder('ATSP0')
        time.sleep(0.5)
        test=_pid_oku('010C')
        if test is None:
            print('  [OBD] Socket hatasi baglanti sirasinda')
            _sok_kapat()
            return False
        with _KILIT:
            _VERI['bagli']=True
            _VERI['protokol']='AUTO'
        if len(test)>=3:
            print(f'  [OBD] Baglandi! RPM:{round((test[1]*256+test[2])/4)}')
        else:
            print('  [OBD] Baglandi, ECU henuz cevap vermiyor')
        return True
    except Exception as e:
        print(f'  [OBD] Baglanti hatasi: {e}')
        _sok_kapat()
        return False

def _pid_guvenli(pid):
    """PID oku, hata gelirse 1 kez tekrar dene"""
    d=_pid_oku(pid)
    if d is None:
        time.sleep(0.5)
        d=_pid_oku(pid)
    return d

def guncelle():
    if not _SOK:
        with _KILIT:_VERI['bagli']=False
        return False
    basarili=0
    d=_pid_guvenli('010C')
    if d is None:
        with _KILIT:_VERI['bagli']=False
        _sok_kapat()
        print('  [OBD] Socket koptu (RPM)')
        return False
    if len(d)>=3:
        with _KILIT:_VERI['rpm']=round((d[1]*256+d[2])/4)
        basarili+=1
    d=_pid_guvenli('010D')
    if d is None:
        with _KILIT:_VERI['bagli']=False
        _sok_kapat()
        print('  [OBD] Socket koptu (HIZ)')
        return False
    if len(d)>=2:
        with _KILIT:_VERI['hiz']=d[1]
        basarili+=1
    d=_pid_guvenli('0105')
    if d is None:
        with _KILIT:_VERI['bagli']=False
        _sok_kapat()
        print('  [OBD] Socket koptu (SICAKLIK)')
        return False
    if len(d)>=2:
        with _KILIT:_VERI['sicaklik']=d[1]-40
        basarili+=1
    d=_pid_guvenli('0104')
    if d is None:
        with _KILIT:_VERI['bagli']=False
        _sok_kapat()
        print('  [OBD] Socket koptu (MOTOR_YUK)')
        return False
    if len(d)>=2:
        with _KILIT:_VERI['motor_yuk']=round(d[1]*100/255)
        basarili+=1
    r=_gonder('ATRV')
    if r is None:
        time.sleep(0.5)
        r=_gonder('ATRV')
    if r is None:
        with _KILIT:_VERI['bagli']=False
        _sok_kapat()
        print('  [OBD] Socket koptu (VOLTAJ)')
        return False
    if r:
        try:
            v=float(r.replace('V','').replace('>','').strip())
            with _KILIT:_VERI['voltaj']=round(v,1)
            basarili+=1
        except:pass
    with _KILIT:_VERI['bagli']=True
    return True

def hata_kodlari_oku():
    return[]

def veri():
    with _KILIT:return dict(_VERI)

def _dongu():
    time.sleep(10)
    _hata=0
    while True:
        try:
            if not _SOK:
                if baglan():
                    _hata=0
                    time.sleep(0.5)
                else:
                    _hata+=1
                    bekle=min(30*_hata,120)
                    print(f'  [OBD] {bekle}sn sonra tekrar')
                    time.sleep(bekle)
            else:
                if guncelle():
                    _hata=0
                    time.sleep(0.5)
                else:
                    _hata+=1
                    bekle=min(30*_hata,120)
                    time.sleep(bekle)
        except Exception as e:
            print(f'  [OBD] Dongu hata: {e}')
            time.sleep(30)

def basla():
    t=threading.Thread(target=_dongu,daemon=True)
    t.start()
    print('  [OK] OBD-II sistemi aktif (BT socket)')

def _kur():
    hatalar=[]
    print('[1/2] /api/obd endpoint...')
    try:
        with open('/home/ford/ford_web.py',encoding='utf-8') as f:s=f.read()
        if 'api/obd' in s:print('  [OK] zaten var')
        elif '\n    return app\n' in s:
            ek='\n    @app.route("/api/obd")\n    def _obd_veri():\n        try:\n            import ford_obd\n            return jsonify(ford_obd.veri())\n        except Exception as e:\n            return jsonify({"hata":str(e)})\n'
            s=s.replace('\n    return app\n',ek+'\n    return app\n',1)
            with open('/home/ford/ford_web.py','w',encoding='utf-8') as f:f.write(s)
            import py_compile;py_compile.compile('/home/ford/ford_web.py',doraise=True)
            print('  [OK]')
        else:hatalar.append('return app yok');print('  [HATA]')
    except Exception as e:hatalar.append(str(e));print(f'  [HATA] {e}')
    print('[2/2] OBD baslangic kodu...')
    try:
        with open('/home/ford/ford_faz3.py',encoding='utf-8') as f:s=f.read()
        if 'ford_obd' in s:print('  [OK] zaten var')
        else:
            m='        try:\n            _ad = sd.query_devices'
            if m in s:
                b='        try:\n            import ford_obd\n            ford_obd.basla()\n        except Exception as _obd_e:\n            print(f"  [!] OBD baslatilamadi: {_obd_e}")\n\n'
                s=s.replace(m,b+m,1)
                with open('/home/ford/ford_faz3.py','w',encoding='utf-8') as f:f.write(s)
                import py_compile;py_compile.compile('/home/ford/ford_faz3.py',doraise=True)
                print('  [OK]')
            else:hatalar.append('marker yok');print('  [HATA]')
    except Exception as e:hatalar.append(str(e));print(f'  [HATA] {e}')
    print()
    if hatalar:print(f'HATALAR: {hatalar}')
    else:
        print('='*50)
        print('KURULUM TAMAM!')
        print('sudo systemctl restart ford')
        print('='*50)

if __name__=='__main__':
    if os.geteuid()!=0:
        print('sudo ile calistir!');exit(1)
    _kur()
