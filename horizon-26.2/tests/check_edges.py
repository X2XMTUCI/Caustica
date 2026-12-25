from pathlib import Path
import numpy as np
import re, sys, subprocess
root=Path(__file__).parent
def read_probe():
    exe, runtime = map(Path, sys.argv[1:])
    txt=subprocess.check_output([exe.resolve(), runtime.resolve()],stderr=subprocess.STDOUT,text=True,errors='replace')
    assert 'NGX 15) created for 1920x1080' in txt
    ret=re.findall(r'yaw=([-\d+.]+) pitch=([-\d+.]+) outer err=(\d+)/(\d+) top-right err=(\d+)/(\d+) interior err=(\d+)',txt)
    assert len(ret)==9
    return np.array(ret,dtype=float)
b=read_probe()
assert b[:,3].sum()>0 and b[:,5].sum()>0
assert not b[:,2].any() and not b[:,4].any()
print('GPU 1920x1080 outer strip err/total', *map(int,[b[:,2].sum(),b[:,3].sum()]))
print('GPU 1920x1080 top-right strip err/total', *map(int,[b[:,4].sum(),b[:,5].sum()]))
# Check guide projection, with valid, missing, and out-of-frame source history.
size=np.array([960.,540.])
focal=np.array([.8032643,1.4280255])
lim=1-1/size
x,y=np.meshgrid(np.arange(960),np.arange(540))
pos=np.stack((x,y),axis=-1).reshape(-1,2)
pos=pos[(np.abs((pos+.5)/size-.5)>.39).any(axis=1)]
p=((pos+.5)/size-.5)*[2,-2]
def turn(v,yaw,pitch):
    x,y=np.deg2rad([yaw,pitch])
    a,b,c,d=np.cos(x),np.sin(x),np.cos(y),np.sin(y)
    u,w=(v/focal).T
    return np.stack((a*u+b,c*w+d*(a-b*u)),axis=1)*focal/(c*(a-b*u)-d*w)[:,None]
def bounded(out,drawn):
    d=drawn-out
    u=((1-np.sign(d)*out)/np.maximum(3*abs(d),1e-7)).clip(0,1)
    return out+d*u*(2-u)
def invert(drawn,shift):
    mag=abs(shift)
    b=(1-np.sign(shift)*drawn).clip(0,2*mag)
    a=6*b/(1+np.sqrt(1+4*b/np.maximum(mag,1e-7)))
    return drawn-np.sign(shift)*(a-b)
def inverseTurn(q,yaw,pitch):
    x,y=np.deg2rad([yaw,pitch])
    a,b,c,d=np.cos(x),np.sin(x),np.cos(y),np.sin(y)
    u,w=(q/focal).T
    return np.stack((a*u-b*(c+d*w),c*w-d),axis=1)*focal/(b*u+a*(c+d*w))[:,None]
total=0
for yaw,pitch in b[:,0:2]:
    q=turn(p,yaw,-pitch)
    s=bounded(p,q)
    exposed=(abs(q)>1).any(axis=1)
    total+=exposed.sum()
    assert np.isfinite(s).all() and (abs(s)<1).all()
    full=inverseTurn(s,yaw,-pitch)
    target=invert(s,s-full)
    for i in range(2):
        target=invert(s,turn(target,yaw,-pitch)-target)
    error=abs((target-p)*size*.5).max()
    print('round trip',yaw,pitch,'worst error in guide pixels',round(error,4))
    assert error<.08
    assert (abs((s[exposed]-p[exposed])*.5*size)<.1*size).all()
    assert np.allclose(bounded(p,p),p)
print('Tapered guide samples in previously exposed strips',total)
