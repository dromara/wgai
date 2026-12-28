"""One-time offline migration of body -> base_link and both footprints. No ROS writes."""
import argparse
import math
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import time
import yaml

CONFIG = Path('/home/ros/nav2_params_fastlio.yaml')
MAPS = ('local_costmap', 'global_costmap')


def target(doc):
    tf = doc['agv_base_link']['ros__parameters']
    if tf['parent_frame'] != 'body' or tf['child_frame'] != 'base_link':
        raise ValueError('Expected body -> base_link')
    x, y = float(tf['x']), float(tf['y'])
    if not (-5 < x < .5 and -.9 < y < 1.2):
        raise ValueError('Unexpected base_link offset')
    # Same body edges as ObstacleGuardService, transformed by the installed TF.
    return [[round(i-x, 6), round(j-y, 6)] for i,j in
            ((.50,-.90),(.50,1.20),(-5,1.20),(-5,-.90))]


def field(node, key):
    matches = [v for k,v in node.value if k.value == key]
    if len(matches) != 1:
        raise ValueError('Missing or duplicate '+key)
    return matches[0]


X, Y = -2.45, 0.15


def patch(text):
    root, doc = yaml.compose(text, Loader=yaml.SafeLoader), yaml.safe_load(text)
    tf = doc['agv_base_link']['ros__parameters']
    node = field(field(root,'agv_base_link'),'ros__parameters')
    original = target(doc)
    if (tf['x'],tf['y']) not in [(-2.8,.175),(-2.8,.15),(-2.45,.15)]:
        raise ValueError('Unexpected base_link offset. Check installed calibration before migration.')
    edits = []
    for axis,number in [('x',X),('y',Y)]:
        item = field(node,axis)
        if tf[axis] != number:
            edits.append((item.start_mark.index,item.end_mark.index,str(number)))
            tf[axis]=number
    points=target(doc)
    for name in MAPS:
        params=doc[name][name]['ros__parameters']
        p=field(field(field(root,name),name),'ros__parameters')
        if params['robot_base_frame']!='base_link' or not isinstance(params['footprint'],str):
            raise ValueError('Unexpected costmap frame or type: '+name)
        old=yaml.safe_load(params['footprint'])
        if old==points:
            continue
        if old!=original:
            raise ValueError('Existing footprint and offset disagree: '+name+' '+str(old))
        item=field(p,'footprint')
        params['footprint']=str(points)
        edits.append((item.start_mark.index,item.end_mark.index,'"'+str(points)+'"'))
    for begin,end,value in sorted(edits,reverse=True):
        text=text[:begin]+value+text[end:]
    if yaml.safe_load(text)!=doc:
        raise ValueError('Unexpected configuration change')
    return text


def replace(path, data, initial):
    info=path.stat()
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
        name=Path(f.name)
    try:
        with name.open('wb') as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        if hasattr(os,'chown'):
            os.chown(name,info.st_uid,info.st_gid)
        os.chmod(name,stat.S_IMODE(info.st_mode))
        if path.read_bytes()!=initial or name.read_bytes()!=data:
            raise ValueError('Concurrent edit or write failure')
        os.replace(name,path)
    finally:
        if name.exists():
            name.unlink()


def migrate(path, mode):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected regular file '+str(path))
    backup=path.with_name(path.name+'.before-chassis245')
    before=path.read_bytes()
    if mode=='rollback':
        original=backup.read_bytes()
        if patch(original.decode()).encode()!=before:
            raise ValueError('File changed since migration. Refusing to overwrite other changes.')
        replace(path,original,before)
        print('Restored',backup)
        return
    after=patch(before.decode()).encode()
    print('Target body -> base_link:',X,Y,'footprints:',target(yaml.safe_load(after)))
    if before==after:
        print('Already set')
        return
    if mode!='apply':
        print('Dry run only')
        return
    if backup.exists():
        if backup.is_symlink() or backup.read_bytes()!=before:
            raise ValueError('Different backup already exists: '+str(backup))
    else:
        with backup.open('xb') as f:
            f.write(before)
    print('Backup:',backup)
    replace(path,after,before)
    print('Geometry updated. Restart launch and initialize pose.')



def check_tf(msg):
    t=msg.transform.translation
    q=msg.transform.rotation
    if (msg.header.frame_id.strip('/')!='body' or
            not all(math.isclose(v,w,abs_tol=1e-6) for v,w in
                    zip((t.x,t.y,t.z,q.x,q.y,q.z,abs(q.w)), (X,Y,0,0,0,0,1)))):
        raise ValueError('Unexpected body -> base_link static transform: '+str(msg))


def verify():
    import rclpy
    from tf2_msgs.msg import TFMessage
    from rclpy.qos import QoSProfile, DurabilityPolicy, ReliabilityPolicy
    text=CONFIG.read_bytes().decode()
    if patch(text)!=text:
        raise ValueError('YAML not migrated')
    rclpy.init()
    node=rclpy.create_node('check_chassis_geometry')
    transforms=[]
    qos=QoSProfile(depth=50,durability=DurabilityPolicy.TRANSIENT_LOCAL,reliability=ReliabilityPolicy.RELIABLE)
    node.create_subscription(TFMessage,'/tf_static',
        lambda m: transforms.extend(t for t in m.transforms if t.child_frame_id.strip('/')=='base_link'),qos)
    try:
        deadline=time.monotonic()+5
        while time.monotonic()<deadline:
            rclpy.spin_once(node,timeout_sec=.2)
    finally:
        node.destroy_node()
        rclpy.shutdown()
    if not transforms:
        raise ValueError('No static base_link transform')
    for msg in transforms:
        check_tf(msg)
    print('PASS body -> base_link',X,Y)
    points = target(yaml.safe_load(CONFIG.read_bytes()))
    for name in MAPS:
        node = '/'+name+'/'+name
        def get(key):
            output = subprocess.check_output(['ros2','param','get',node,key],text=True,timeout=15)
            return output.strip().split('value is:',1)[-1].strip()
        actual = yaml.safe_load(get('footprint'))
        if isinstance(actual,str):
            actual = yaml.safe_load(actual)
        if get('robot_base_frame')!='base_link' or len(actual)!=4 or any(
            len(a)!=2 or any(not math.isclose(x,y,abs_tol=1e-6) for x,y in zip(a,b))
            for a,b in zip(actual,points)):
            raise ValueError(node+' unexpected runtime footprint '+str(actual))
        print('PASS',node,'5.50 x 2.10 m',actual,'padding',get('footprint_padding'))


if __name__=='__main__':
    cli=argparse.ArgumentParser()
    modes=cli.add_mutually_exclusive_group()
    for opt in ('apply','rollback','verify'):
        modes.add_argument('--'+opt,dest='mode',action='store_const',const=opt)
    mode=cli.parse_args().mode
    if mode=='verify':
        verify()
    else:
        migrate(CONFIG,mode)
