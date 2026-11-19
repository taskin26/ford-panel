"""Ford OBD-II modulu - dogrudan seri port (python-obd KULLANMAZ)
Torque gibi calisir: baglanti acik kalir, ATZ gondermez, yavas sorgular.
"""
import serial,threading,time,os

_PORT=None
_KILIT=threading.Lock()
_VERI={'rpm':0,'hiz':0,'sicaklik':0,'yakit':0,'motor_yuk':0,'voltaj':0,'basinc':0,'bagli':False,'protokol':'','hata_kodlari':[]}

def _gonder(cmd):
    """ELM327'ye komut gonder, cevabi al"""
    global _PORT
    if not _PORT:return ''
    try:
        _PORT.flushInput()
        _PORT.write((cmd+'\r').encode())
        time.sleep(0.8)
        buf=b''
        while _PORT.in_waiting:
            buf+=_PORT.read(_PORT.in_waiting)
            time.sleep(0.1)
        return buf.decode('ascii','ignore').strip()
    except:
        return ''

def _pid_oku(pid):
    """OBD PID sorgula, ham byte degerlerini dondur"""
    cevap=_gonder(pid)
    if not cevap or 'NO DATA' in cevap or 'ERROR' in cevap or 'UNABLE' in cevap:
        return None
    # Satirlari ayir, > isareti ve bosluk temizle
    satirlar=cevap.replace('>','').strip().split('\r')
    for s in satirlar:
        s=s.strip()
        # 41 xx yy zz formatinda cevap bul
        parcalar=s.split()
        if len(parcalar)>=3 and parcalar[0]=='41':
            try:
                return [int(x,16) for x in parcalar[1:]]
            except:
                continue
    return None

def baglan():
    """Seri port ac ve ELM327'yi basit sekilde hazirla"""
    global _PORT
    if not os.path.exists('/dev/rfcomm0'):
        return False
    try:
        s=serial.Serial('/dev/rfcomm0',38400,timeout=2)
        time.sleep(0.5)
        # Buffer temizle
        s.flushInput()
        s.flushOutput()
        # ATZ GONDERME - adaptoru kilitliyor!
        # Sadece echo kapat ve protokol sec
        _PORT=s
        r=_gonder('ATE0')
        time.sleep(0.3)
        r=_gonder('ATL0')
        time.sleep(0.3)
        r=_gonder('ATS0')
        time.sleep(0.3)
        r=_gonder('ATSP6')
        time.sleep(0.5)
        # Test: RPM oku
        test=_pid_oku('010C')
        if test:
            with _KILIT:
                _VERI['bagli']=True
                _VERI['protokol']='ISO 15765-4 (CAN 11/500)'
            print('  [OBD] Baglandi!')
            return True
        else:
            print('  [OBD] Baglanti basarisiz - PID okunamadi')
            try:s.close()
            except:pass
            _PORT=None
            return False
    except Exception as e:
        print(f'  [OBD] Hata: {e}')
        _PORT=None
        return False

def guncelle():
    """Temel verileri oku"""
    global _PORT
    if not _PORT:
        with _KILIT:_VERI['bagli']=False
        return
    try:
        # RPM: PID 010C -> (A*256+B)/4
        d=_pid_oku('010C')
        if d and len(d)>=3:
            with _KILIT:_VERI['rpm']=round((d[1]*256+d[2])/4)
        elif d is None:
            # Baglanti kopmus olabilir
            with _KILIT:_VERI['bagli']=False
            _PORT=None
            print('  [OBD] Baglanti koptu')
            return
        time.sleep(0.5)
        # Hiz: PID 010D -> A
        d=_pid_oku('010D')
        if d and len(d)>=2:
            with _KILIT:_VERI['hiz']=d[1]
        time.sleep(0.5)
        # Motor sicakligi: PID 0105 -> A-40
        d=_pid_oku('0105')
        if d and len(d)>=2:
            with _KILIT:_VERI['sicaklik']=d[1]-40
        time.sleep(0.5)
        # Motor yuku: PID 0104 -> A*100/255
        d=_pid_oku('0104')
        if d and len(d)>=2:
            with _KILIT:_VERI['motor_yuk']=round(d[1]*100/255)
        time.sleep(0.5)
        # Voltaj: PID ATRV (ELM327 ozel komut)
        r=_gonder('ATRV')
        if r:
            try:
                v=float(r.replace('V','').strip())
                with _KILIT:_VERI['voltaj']=round(v,1)
            except:pass
        with _KILIT:_VERI['bagli']=True
    except Exception as e:
        print(f'  [OBD] Guncelle hata: {e}')
        with _KILIT:_VERI['bagli']=False
        _PORT=None

def hata_kodlari_oku():
    d=_pid_oku('03')
    return[]

def veri():
    with _KILIT:return dict(_VERI)

def _dongu():
    time.sleep(15)
    while True:
        try:
            if not _PORT:
                baglan()
                time.sleep(30)
            else:
                guncelle()
                time.sleep(15)
        except Exception as e:
            print(f'  [OBD] Dongu hata: {e}')
            time.sleep(30)

def basla():
    t=threading.Thread(target=_dongu,daemon=True)
    t.start()
    print('  [OK] OBD-II sistemi aktif')


def _kur():
    """Tek seferlik kurulum"""
    import subprocess,sys
    hatalar=[]

    print('[1/4] rfcomm bind servisi...')
    servis="""[Unit]
Description=RFCOMM bind for ELM327 OBD-II
After=bluetooth.target
Requires=bluetooth.target

[Service]
Type=oneshot
ExecStartPre=/bin/sleep 3
ExecStart=/usr/bin/rfcomm bind 0 AA:BB:CC:11:22:33 1
RemainAfterExit=yes

[Install]
WantedBy=multi-user.target
"""
    try:
        with open('/etc/systemd/system/ford-rfcomm.service','w') as f:f.write(servis)
        subprocess.run(['systemctl','daemon-reload'],check=True)
        subprocess.run(['systemctl','enable','ford-rfcomm'],check=True,capture_output=True)
        print('  [OK]')
    except Exception as e:
        hatalar.append(str(e));print(f'  [HATA] {e}')

    print('[2/4] /api/obd endpoint...')
    web_path='/home/ford/ford_web.py'
    try:
        with open(web_path,encoding='utf-8') as f:s=f.read()
        if 'api/obd' in s:
            print('  [OK] zaten var')
        elif '\n    return app\n' in s:
            ek='\n    @app.route("/api/obd")\n    def _obd_veri():\n        try:\n            import ford_obd\n            return jsonify(ford_obd.veri())\n        except Exception as e:\n            return jsonify({"hata":str(e)})\n'
            s=s.replace('\n    return app\n',ek+'\n    return app\n',1)
            with open(web_path,'w',encoding='utf-8') as f:f.write(s)
            import py_compile;py_compile.compile(web_path,doraise=True)
            print('  [OK]')
        else:
            hatalar.append('return app yok');print('  [HATA]')
    except Exception as e:
        hatalar.append(str(e));print(f'  [HATA] {e}')

    print('[3/4] OBD baslangic kodu...')
    faz3_path='/home/ford/ford_faz3.py'
    try:
        with open(faz3_path,encoding='utf-8') as f:s=f.read()
        if 'ford_obd' in s:
            print('  [OK] zaten var')
        else:
            marker='        try:\n            _ad = sd.query_devices'
            if marker in s:
                blok='        try:\n            import ford_obd\n            ford_obd.basla()\n        except Exception as _obd_e:\n            print(f"  [!] OBD baslatilamadi: {_obd_e}")\n\n'
                s=s.replace(marker,blok+marker,1)
                with open(faz3_path,'w',encoding='utf-8') as f:f.write(s)
                import py_compile;py_compile.compile(faz3_path,doraise=True)
                print('  [OK]')
            else:
                hatalar.append('marker yok');print('  [HATA]')
    except Exception as e:
        hatalar.append(str(e));print(f'  [HATA] {e}')

    print('[4/4] obd.conf temizle...')
    try:
        p='/etc/systemd/system/ford.service.d/obd.conf'
        if os.path.exists(p):
            os.remove(p)
            subprocess.run(['systemctl','daemon-reload'],check=True)
            print('  [OK] silindi')
        else:
            print('  [OK] zaten yok')
    except Exception as e:
        print(f'  [!] {e}')

    print()
    if hatalar:
        print(f'HATALAR: {hatalar}')
    else:
        print('='*50)
        print('KURULUM TAMAM!')
        print('sudo systemctl restart ford')
        print('='*50)

if __name__=='__main__':
    import sys
    if os.geteuid()!=0:
        print('sudo ile calistir!')
        sys.exit(1)
    _kur()
