"""Offline migration for the known MID360 Nav2 YAML. ROS runtime is read-only."""
import argparse
import os
import stat
import subprocess
import tempfile
from pathlib import Path
import yaml

CONFIG = Path('/home/ros/nav2_params_fastlio.yaml')
OLD = dict(robot_model_type='nav2_amcl::DifferentialMotionModel',
           update_min_d=.25, update_min_a=.2, resample_interval=3)
NEW = dict(robot_model_type='nav2_amcl::OmniMotionModel',
           update_min_d=.1, update_min_a=.05, resample_interval=1)
FRAMES = dict(base_frame_id='body', odom_frame_id='camera_init', global_frame_id='map')


def child(parent, key):
    matches = [v for k,v in parent.value if k.value == key]
    if len(matches) != 1:
        raise ValueError('Missing or duplicate key: '+key)
    return matches[0]


def patch(text):
    obj = yaml.safe_load(text)
    params = obj['amcl']['ros__parameters']
    root = child(child(yaml.compose(text,Loader=yaml.SafeLoader),'amcl'),'ros__parameters')
    for k,v in FRAMES.items():
        if child(root,k).value != v:
            raise ValueError('Unexpected frame '+k)
    if params.get('scan_topic') not in ('/scan','scan'):
        raise ValueError('Check scan_topic')
    edits = []
    for k,v in NEW.items():
        node = child(root,k)
        if params[k] == v:
            continue
        if params[k] != OLD[k]:
            raise ValueError('Unrecognized custom value '+k+'='+str(params[k]))
        edits.append((node.start_mark.index,node.end_mark.index,str(v)))
        params[k] = v
    for start,end,value in sorted(edits,reverse=True):
        text = text[:start]+value+text[end:]
    if yaml.safe_load(text)!=obj:
        raise ValueError('Unexpected change outside AMCL')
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
    backup=path.with_name(path.name+'.before-omni')
    before=path.read_bytes()
    if mode=='rollback':
        original=backup.read_bytes()
        if patch(original.decode()).encode()!=before:
            raise ValueError('File changed since migration. Refusing to overwrite other changes.')
        replace(path,original,before)
        print('Restored',backup)
        return
    after=patch(before.decode()).encode()
    print('Target',NEW)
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
    print('AMCL configuration updated. Restart launch and initialize pose.')


def verify():
    for name,value in {**FRAMES,**NEW}.items():
        output=subprocess.check_output(['ros2','param','get','/amcl',name],text=True,timeout=15)
        if yaml.safe_load(output.split('value is:',1)[-1].strip())!=value:
            raise ValueError(name+' mismatch: '+output)
        print('PASS',name,value)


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
