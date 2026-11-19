"""Ford OBD-II modulu - Torque gibi dogrudan Bluetooth socket
rfcomm KULLANMAZ, /dev/rfcomm0 KULLANMAZ, pyserial KULLANMAZ.
"""
import socket,threading,time,os

_SOK=None
_KILIT=threading.Lock()
_VERI={'rpm':0,'hiz':0,'sicaklik':0,'yakit':0,'motor_yuk':0,'voltaj':0,'basinc':0,'bagli':False,'protokol':'','hata_kodlari':[]}
_MAC='AA:BB:CC:11:22:33'
_KANAL=1

def _gonder(cmd):
    global _SOK
    if not _SOK:return ''
    try:
        _SOK.send((cmd+'\r').encode())
        buf=b''
        t0=time.time()
        while time.time()-t0<3:
            try:
                _SOK.settimeout(0.3)
                d=_SOK.recv(1024)
                if d:
                    buf+=d
                    if b'>' in buf:break
            except socket.timeout:
                if buf:break
            except:break
        return buf.decode('ascii','ignore').strip()
    except:
        return ''

def _pid_oku(pid):
    cevap=_gonder(pid)
    if not cevap or 'NO DATA' in cevap or 'ERROR' in cevap or 'UNABLE' in cevap:
        return None
    for s in cevap.replace('>','').strip().split('\r'):
        s=s.strip()
        p=s.split()
        if len(p)>=3 and p[0]=='41':
            try:return[int(x,16)for x in p[1:]]
            except:continue
    return None

def baglan():
    global _SOK
    try:
        s=socket.socket(socket.AF_BLUETOOTH,socket.SOCK_STREAM,socket.BTPROTO_RFCOMM)
        s.settimeout(10)
        s.connect((_MAC,_KANAL))
        _SOK=s
        time.sleep(0.5)
        # ATZ ile baslat
        _SOK.send(b'ATZ\r')
        time.sleep(2)
        try:_SOK.recv(4096)
        except:pass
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
        _SOK=None
        return False
    except Exception as e:
        print(f'  [OBD] Hata: {e}')
        try:
            if _SOK:_SOK.close()
        except:pass
        _SOK=None
        return False

def guncelle():
    global _SOK
    if not _SOK:
        with _KILIT:_VERI['bagli']=False
        return False
    basarili=0
    # RPM
    d=_pid_oku('010C')
    if d and len(d)>=3:
        with _KILIT:_VERI['rpm']=round((d[1]*256+d[2])/4)
        basarili+=1
    # Hiz
    d=_pid_oku('010D')
    if d and len(d)>=2:
        with _KILIT:_VERI['hiz']=d[1]
        basarili+=1
    # Sicaklik
    d=_pid_oku('0105')
    if d and len(d)>=2:
        with _KILIT:_VERI['sicaklik']=d[1]-40
        basarili+=1
    # Motor yuku
    d=_pid_oku('0104')
    if d and len(d)>=2:
        with _KILIT:_VERI['motor_yuk']=round(d[1]*100/255)
        basarili+=1
    # Voltaj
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
        with _KILIT:_VERI['bagli']=False
        try:_SOK.close()
        except:pass
        _SOK=None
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
            if not _SOK:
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
    print('  [OK] OBD-II sistemi aktif (BT socket)')

def _kur():
    import subprocess
    hatalar=[]
    print('[1/3] /api/obd endpoint...')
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

    print('[2/3] OBD baslangic kodu...')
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

    print('[3/3] eski rfcomm temizle...')
    for p in ['/etc/systemd/system/ford.service.d/obd.conf','/etc/systemd/system/ford-rfcomm.service']:
        if os.path.exists(p):
            os.remove(p)
            print(f'  [OK] {os.path.basename(p)} silindi')
    subprocess.run(['systemctl','daemon-reload'],capture_output=True)
    subprocess.run(['sudo','rfcomm','release','0'],capture_output=True,stderr=subprocess.DEVNULL)
    print('  [OK]')

    print()
    if hatalar:print(f'HATALAR: {hatalar}')
    else:
        print('='*50)
        print('KURULUM TAMAM! rfcomm artik gerekli degil.')
        print('sudo systemctl restart ford')
        print('='*50)

if __name__=='__main__':
    if os.geteuid()!=0:
        print('sudo ile calistir!');exit(1)
    _kur()
