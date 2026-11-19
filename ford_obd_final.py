"""Ford OBD-II modulu - dogrudan seri port, Torque benzeri hizli sorgu"""
import serial,threading,time,os

_PORT=None
_KILIT=threading.Lock()
_VERI={'rpm':0,'hiz':0,'sicaklik':0,'yakit':0,'motor_yuk':0,'voltaj':0,'basinc':0,'bagli':False,'protokol':'','hata_kodlari':[]}

def _gonder(cmd):
    global _PORT
    if not _PORT:return ''
    try:
        _PORT.flushInput()
        _PORT.write((cmd+'\r').encode())
        time.sleep(0.3)
        buf=b''
        t0=time.time()
        while time.time()-t0<2:
            if _PORT.in_waiting:
                buf+=_PORT.read(_PORT.in_waiting)
                if b'>' in buf:break
            time.sleep(0.05)
        return buf.decode('ascii','ignore').strip()
    except:
        return ''

def _pid_oku(pid):
    cevap=_gonder(pid)
    if not cevap or 'NO DATA' in cevap or 'ERROR' in cevap or 'UNABLE' in cevap:
        return None
    for s in cevap.replace('>','').strip().split('\r'):
        s=s.strip()
        parcalar=s.split()
        if len(parcalar)>=3 and parcalar[0]=='41':
            try:return[int(x,16)for x in parcalar[1:]]
            except:continue
    return None

def baglan():
    global _PORT
    if not os.path.exists('/dev/rfcomm0'):return False
    try:
        s=serial.Serial('/dev/rfcomm0',38400,timeout=2)
        time.sleep(0.5)
        s.flushInput()
        s.flushOutput()
        _PORT=s
        # ATZ ile baslat - sadece ilk baglantiada
        s.write(b'ATZ\r')
        time.sleep(3)
        s.read(4096)
        _gonder('ATE0')
        time.sleep(0.3)
        _gonder('ATSP0')
        time.sleep(0.5)
        # Test
        test=_pid_oku('010C')
        if test:
            with _KILIT:
                _VERI['bagli']=True
                _VERI['protokol']='ISO 15765-4 (CAN 11/500)'
            print('  [OBD] Baglandi!')
            return True
        print('  [OBD] PID okunamadi')
        try:s.close()
        except:pass
        _PORT=None
        return False
    except Exception as e:
        print(f'  [OBD] Hata: {e}')
        _PORT=None
        return False

def guncelle():
    global _PORT
    if not _PORT:
        with _KILIT:_VERI['bagli']=False
        return False
    basarili=0
    # RPM: 010C -> (A*256+B)/4
    d=_pid_oku('010C')
    if d and len(d)>=3:
        with _KILIT:_VERI['rpm']=round((d[1]*256+d[2])/4)
        basarili+=1
    # Hiz: 010D -> A
    d=_pid_oku('010D')
    if d and len(d)>=2:
        with _KILIT:_VERI['hiz']=d[1]
        basarili+=1
    # Sicaklik: 0105 -> A-40
    d=_pid_oku('0105')
    if d and len(d)>=2:
        with _KILIT:_VERI['sicaklik']=d[1]-40
        basarili+=1
    # Motor yuku: 0104 -> A*100/255
    d=_pid_oku('0104')
    if d and len(d)>=2:
        with _KILIT:_VERI['motor_yuk']=round(d[1]*100/255)
        basarili+=1
    # Voltaj: ATRV
    r=_gonder('ATRV')
    if r:
        try:
            v=float(r.replace('V','').replace('>','').strip())
            with _KILIT:_VERI['voltaj']=round(v,1)
            basarili+=1
        except:pass
    if basarili>0:
        with _KILIT:_VERI['bagli']=True
        return True
    else:
        # Hicbir PID okunamadi - baglanti kopmus
        with _KILIT:_VERI['bagli']=False
        try:_PORT.close()
        except:pass
        _PORT=None
        print('  [OBD] Baglanti koptu')
        return False

def hata_kodlari_oku():
    return[]

def veri():
    with _KILIT:return dict(_VERI)

def _dongu():
    time.sleep(10)
    while True:
        try:
            if not _PORT:
                if baglan():
                    time.sleep(2)
                else:
                    time.sleep(20)
            else:
                if guncelle():
                    time.sleep(3)
                else:
                    time.sleep(20)
        except Exception as e:
            print(f'  [OBD] Dongu hata: {e}')
            time.sleep(20)

def basla():
    t=threading.Thread(target=_dongu,daemon=True)
    t.start()
    print('  [OK] OBD-II sistemi aktif')

def _kur():
    import subprocess
    hatalar=[]
    print('[1/4] rfcomm bind servisi...')
    servis='[Unit]\nDescription=RFCOMM bind ELM327\nAfter=bluetooth.target\nRequires=bluetooth.target\n\n[Service]\nType=oneshot\nExecStartPre=/bin/sleep 3\nExecStart=/usr/bin/rfcomm bind 0 AA:BB:CC:11:22:33 1\nRemainAfterExit=yes\n\n[Install]\nWantedBy=multi-user.target\n'
    try:
        with open('/etc/systemd/system/ford-rfcomm.service','w') as f:f.write(servis)
        subprocess.run(['systemctl','daemon-reload'],check=True)
        subprocess.run(['systemctl','enable','ford-rfcomm'],check=True,capture_output=True)
        print('  [OK]')
    except Exception as e:hatalar.append(str(e));print(f'  [HATA] {e}')

    print('[2/4] /api/obd endpoint...')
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

    print('[3/4] OBD baslangic kodu...')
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

    print('[4/4] obd.conf temizle...')
    p='/etc/systemd/system/ford.service.d/obd.conf'
    if os.path.exists(p):
        os.remove(p)
        subprocess.run(['systemctl','daemon-reload'])
        print('  [OK] silindi')
    else:print('  [OK] zaten yok')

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
