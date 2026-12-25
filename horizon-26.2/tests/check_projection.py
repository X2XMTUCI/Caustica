"""Projection consistency for the temporal guide shader, independent of the test world."""
import math,numpy as np
rng=np.random.default_rng(26)
near,far=.05,2048
P=np.array([[.80,0,0,0],[0,1.42,0,0],[0,0,near/(far-near),far*near/(far-near)],[0,0,-1,0]],dtype=float)
def T():
    x,y=rng.uniform(-.035,.035,size=2)
    a,b,c,d=math.cos(x),math.sin(x),math.cos(y),math.sin(y)
    return P@np.array([[a,0,b,0],[d*b,c,-d*a,0],[-c*b,d,c*a,0],[0,0,0,1]])@np.linalg.inv(P)
def project(M,p):
    q=M@p
    return q[:3]/q[3]
err=0.
for n in range(5000):
    F,B=T(),T()
    A=np.linalg.inv(F)
    q=np.array([*rng.uniform(-.8,.8,2),rng.uniform(1.e-6,1),1])
    v=rng.uniform(-.01,.01,2)
    old=q.copy()
    old[:2]+=v
    old[2]*=.9
    p=project(F,q)
    before=project(B,old)
    t=np.array([*p[:2],0,1])
    src=project(A,t)[:2]
    depth=(q[2]*(A[3]@t)-A[2]@t)/(A[2,2]-q[2]*A[3,2])
    recovered=project(B,np.array([*(src+v),q[2],1]))[:2]
    err=max(err,abs(depth-p[2]),np.max(abs(recovered-before[:2])),np.max(abs(src-q[:2])))
assert err<1e-10
print('5000 projection checks, largest absolute error',err)
