"""One-time offline migration of the two base_link footprints. No ROS writes."""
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


def patch(text):
    root, doc = yaml.compose(text, Loader=yaml.SafeLoader), yaml.safe_load(text)
    field(root, 'agv_base_link')
    points = target(doc)
    value = str(points)
    edits = []
    for name in MAPS:
        params = doc[name][name]['ros__parameters']
        node = field(field(field(root,name),name),'ros__parameters')
        if params['robot_base_frame'] != 'base_link':
            raise ValueError(name+' must use base_link')
        fp = field(node,'footprint')
        if not isinstance(params['footprint'],str):
            raise ValueError(name+' needs a string footprint')
        old = yaml.safe_load(params['footprint'])
        if old == points:
            continue
        if old != [[3.35,-1.025],[3.35,1.025],[-2.4,1.025],[-2.4,-1.025]]:
            raise ValueError(name+' has a different custom footprint, leaving file untouched: '+str(old))
        edits.append((fp.start_mark.index,fp.end_mark.index))
        params['footprint'] = value
    for start,end in sorted(edits,reverse=True):
        text = text[:start]+'"'+value+'"'+text[end:]
    if yaml.safe_load(text) != doc:
        raise ValueError('Unexpected YAML change')
    return text, points


def migrate(path, apply):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Expected regular file '+str(path))
    info = path.stat()
    before = path.read_bytes()
    updated, points = patch(before.decode('utf-8'))
    after = updated.encode('utf-8')
    print('Target 5.50 x 2.10 m in base_link:', points)
    if before == after:
        print('Both footprints already match.')
        return
    if not apply:
        print('Dry run only. Stop launch before --apply.')
        return
    backup = path.with_name(path.name+'.before550.'+str(time.time_ns()))
    with backup.open('xb') as f:
        f.write(before)
    os.chmod(backup,stat.S_IMODE(info.st_mode))
    print('Backup:',backup)
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
        tmp = Path(f.name)
        try:
            f.write(after)
            f.flush()
            os.fsync(f.fileno())
            if hasattr(os,'chown'):
                os.chown(tmp,info.st_uid,info.st_gid)
            os.chmod(tmp,stat.S_IMODE(info.st_mode))
        except Exception:
            f.close()
            tmp.unlink()
            raise
    try:
        if path.read_bytes()!=before or tmp.read_bytes()!=after:
            raise ValueError('Concurrent modification or incomplete write')
        os.replace(tmp,path)
    finally:
        if tmp.exists():
            tmp.unlink()
    print('Updated. Start the ROS launch again to load the new file.')


def verify():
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


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--apply',action='store_true')
    mode.add_argument('--verify',action='store_true')
    args = parser.parse_args()
    if args.verify:
        verify()
    else:
        migrate(CONFIG,args.apply)
