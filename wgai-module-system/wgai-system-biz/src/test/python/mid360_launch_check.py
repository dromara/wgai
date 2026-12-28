"""Offline regression for the single-file launch. No ROS, child processes or robot IO."""
import ast
import os
import sys
import types
from pathlib import Path

path=Path(sys.argv[1])
text=path.read_text(encoding='utf-8')
tree=ast.parse(text, feature_version=(3,10))
class Stub:
    def __init__(self,*args,**kw):
        self.args=args
        self.kw=kw
        self.items=list(args[0]) if args and isinstance(args[0],list) else []
    def add_action(self,a):
        self.items.append(a)

ns={'__file__':str(path),'__name__':'test'}
for imp in ast.walk(tree):
    if isinstance(imp,ast.ImportFrom):
        for a in imp.names:
            ns[a.name]=type(a.name,(Stub,),{})
mod=types.ModuleType('launch.actions')
mod.SetLaunchConfiguration=ns['SetLaunchConfiguration']
sys.modules['launch.actions']=mod
tree.body=[n for n in tree.body if not isinstance(n,ast.ImportFrom)]
os.environ['LIDAR_TYPE']='mid360'
exec(compile(tree,str(path),'exec'),ns)
ns.update(build_preflight_logs=lambda:[],resolve_initial_map=lambda:'map',resolve_base_link_tf=lambda f:(0,0,'test'))
names=['imu','lidar','filtered','odom','tf','base']
def check(freeze=None,offset=None,omit=None):
    streams=ns['_Streams'](names)
    for i in range(31):
        now=i/10
        for name in names:
            if name!=omit:
                stamp=1000+(0 if freeze==name else now)-(.8 if offset==name else 0)
                streams.update(name,stamp,now)
        ready=streams.ready(now,1000+now)
        if freeze or offset or omit or i<20:
            assert not ready
    return ready
assert check()
for name in names:
    assert not check(freeze=name)
    assert not check(offset=name)
    assert not check(omit=name)
ctx=types.SimpleNamespace(is_shutdown=False)
def exit_actions(action,rc):
    return action.kw['on_exit'](types.SimpleNamespace(returncode=rc),ctx)
parent=ns['generate_launch_description']()
proc=parent.items[-1]
assert proc.kw['name']=='mid360_stack'
for i in range(3):
    delay=exit_actions(proc,75)[1]
    assert delay.kw['period']==3
    proc=delay.kw['actions'][-1]
assert isinstance(exit_actions(proc,75)[-1],ns['EmitEvent'])
assert isinstance(exit_actions(parent.items[-1],2)[-1],ns['EmitEvent'])
assert not exit_actions(proc,0)
outcome={'filtered':'true'}
initial=ns['_stack'](outcome).items
probe=initial[-1]
assert probe.kw['name']=='check_sensor'
stage=exit_actions(probe,0)
assert stage[-1].kw['name']=='check_lio'
assert 'mapping.launch.py' in str(stage[1].args[0].args)
assert 'bringup_launch.py' in str(exit_actions(stage[-1],0)[1].args[0].args)
for gate in [probe,stage[-1]]:
    assert isinstance(exit_actions(gate,75)[0],ns['EmitEvent']) and outcome['code']==75
ctx.is_shutdown=True
assert not exit_actions(probe,0) and not exit_actions(stage[-1],0)
assert not exit_actions(parent.items[-1],75)
ns['LIDAR_TYPE']='unitree_l1'
assert isinstance(ns['generate_launch_description']().items[-1],ns['TimerAction'])
print('PASS Python 3.10 syntax, stable/absent/frozen/skewed streams, FAST-LIO and Nav2 gates, four attempts, Ctrl-C, non-MID360 branch')
pos=types.SimpleNamespace(x=0,y=0,z=0)
rotation=types.SimpleNamespace(x=0,y=0,z=0,w=1)
assert ns['_valid_pose'](pos,rotation)
pos.y=float('nan')
assert not ns['_valid_pose'](pos,rotation)
pos.y=0
rotation.w=0
assert not ns['_valid_pose'](pos,rotation)
print('PASS odometry/TF validity')
# Run the real probe loop using synthetic ROS sensor headers and a monotonic clock.
import struct
import time
from unittest.mock import patch
from types import SimpleNamespace as Obj
def module(name,**kwargs):
    m=types.ModuleType(name)
    m.__dict__.update(kwargs)
    sys.modules[name]=m
    return m
clock=[0]
callbacks={}
class FakeNode:
    def create_subscription(self,kind,topic,callback,qos,raw):
        assert raw == (topic!='/Odometry')
        callbacks[topic]=callback
    def count_publishers(self,t): return 1
    def destroy_node(self): pass
def header():
    return Obj(stamp=Obj(sec=1000+clock[0]//10,nanosec=clock[0]%10*100000000), frame_id='camera_init')
rotation.w=1
def spin(node,timeout_sec):
    clock[0]+=1
    h=header()
    for topic,cb in callbacks.items():
        if topic=='/Odometry':
            cb(Obj(header=h,child_frame_id='body',pose=Obj(pose=Obj(position=pos,orientation=rotation))))
        else:
            cb(struct.pack('<4BiI',0,1,0,0,h.stamp.sec,h.stamp.nanosec))
class FakeBuffer:
    def lookup_transform(self,parent,child,when):
        assert parent=='camera_init' and child in ('body','base_link')
        return Obj(header=header(),transform=Obj(translation=pos,rotation=rotation))
module('rclpy',init=lambda args:None,create_node=lambda name:FakeNode(),ok=lambda:True,spin_once=spin,shutdown=lambda:None)
module('rclpy.qos',qos_profile_sensor_data=1)
module('rclpy.time',Time=object)
module('tf2_ros',Buffer=FakeBuffer,TransformListener=lambda b,n:None,TransformException=RuntimeError)
module('sensor_msgs.msg',Imu=object())
module('nav_msgs.msg',Odometry=object())
module('livox_ros_driver2.msg',CustomMsg=object())
with patch.object(time,'monotonic',lambda:clock[0]/10),patch.object(time,'time',lambda:1000+clock[0]/10):
    for phase,filtered in [('sensor',True),('lio',True),('lio',False)]:
        callbacks.clear()
        assert ns['_probe'](phase,filtered)==0
        assert ('/livox/lidar_filtered' in callbacks)==(phase=='lio' and filtered)
print('PASS raw message, odometry and TF probe callbacks, self filter both settings')
