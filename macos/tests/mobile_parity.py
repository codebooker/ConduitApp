"""Compare a packaged Mac library with a host build of the mobile Rust crate."""
import ctypes as c
import math
import sys

P, B, S = c.c_void_p, c.c_uint8, c.c_int16
PCM = S * 160

def render(path, mode):
    lib = c.CDLL(path)
    def bind(name, result, *params):
        fn = getattr(lib, 'conduit_' + name)
        fn.restype, fn.argtypes = result, params
        return fn
    star = mode == 'D-STAR'
    codec = 'r2_star_' if star else 'r2_trial_'
    tx = bind(codec + 'new', P)()
    rx = bind('r2_rx_init', P, B)(1 if star else 2)
    assert tx and rx
    encode = bind('r2_star_word' if star else 'encode49', c.c_int32, P, P, P)
    pack = bind('pack49', c.c_int32, P, P)
    decode = bind('r2_rx_frame', None, P, P, c.c_size_t, P)
    frames = []
    try:
        for i in range(180):
            x = PCM(*(int((9200*math.sin(n*.091)+3700*math.sin(n*.187))*math.sin(n*.0009))
                      if i%47 > 3 else 0 for n in range(i*160, (i+1)*160)))
            bits, word, out = (B*49)(), (B*9)(), PCM()
            status = encode(tx, x, word if star else bits)
            if star and status == 0:
                frames.append((b'', b''))
                continue
            assert status == int(star)
            if mode == 'DMR':
                assert pack(bits, word) == 0
            payload = bits if mode == 'NXDN/YSF' else word
            sent = bytes(payload)
            if i % 11 == 3:
                payload[i%len(payload)] ^= 1
            decode(rx, payload, len(payload), out)
            frames.append((sent,bytes(out)))
    finally:
        bind(codec + 'free',None,P)(tx)
        bind('r2_rx_drop',None,P)(rx)
    assert any(any(samples) for _,samples in frames)
    return frames

for mode in ('DMR','D-STAR','NXDN/YSF'):
    mac, mobile = (render(path,mode) for path in sys.argv[1:])
    for index, (a,b) in enumerate(zip(mac,mobile)):
        assert a[0]==b[0], (mode,index,'TX')
        assert a[1]==b[1], (mode,index,'RX')
    print('PASS',mode,len(mac),'input frames, identical payloads and decoded samples')
