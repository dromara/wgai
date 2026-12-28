#!/usr/bin/env bash
# WG-AI ROS2 Humble Smac + RPP. Use only on an isolated stationary machine.
set -eo pipefail
if [ "$EUID" -ne 0 ]; then echo '请使用 sudo bash /home/ros/update_nav.sh'; exit 1; fi
umask 022
cd /home/ros
log=$(mktemp /var/log/wgai-nav-XXXXXXXX.log)
echo "更新日志 $log"
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
python3 -I -u - "$@" 2>&1 <<'WGAI_PYTHON' | tee -a "$log"
"""Run from the self-contained Bash distribution on the robot."""
import base64, hashlib, json, os, re, shutil, signal, subprocess, sys, tempfile, time
from pathlib import Path
import xml.etree.ElementTree as ET

HOME = Path('/home/ros')
START = HOME / 'start_nav.sh'
ROOT = Path('/var/lib/wgai-nav')
UNIT = 'robot-nav.service'
RPP = 'nav2_regulated_pure_pursuit_controller'
SMAC = 'nav2_smac_planner'
PACKAGES = [RPP, SMAC]
HOOK = re.compile(r'^[ \t]*(?:source|\.)[ \t]+["\x27]?/[\w./-]*/wgai_(?:tail(?:_start)?|smac_rpp)_ws[\w.-]*/install/(?:local_)?setup\.bash["\x27]?[ \t]*(?:\|\|\s*exit 1)?[ \t]*(?:#.*)?$', re.M)
LAUNCH = re.compile(r'^[ \t]*exec\s+ros2\s+launch\s+/home/ros/robot_full\.launch\.py(?:[ \t].*)?$', re.M)
def require(ok, msg):
    if not ok: raise RuntimeError(msg)

def run(*cmd, timeout=60, output=False, cwd=None):
    cmd = list(map(str,cmd))
    if not output: print('+', ' '.join(cmd), flush=True)
    r = subprocess.run(cmd, cwd=cwd, check=True, timeout=timeout,
                       stdout=subprocess.PIPE if output else None)
    return r.stdout.decode().strip() if output else ''

def get(*args, timeout=15):
    return run(*args, output=True, timeout=timeout)

def atomic(path, data, template=None):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as f:
        tmp = Path(f.name)
        f.write(data)
        if template:
            st = template.stat()
            os.fchown(f.fileno(),st.st_uid,st.st_gid)
            shutil.copystat(template,tmp)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp,path)
    fd = os.open(path.parent,os.O_RDONLY)
    try: os.fsync(fd)
    finally: os.close(fd)

def patch(old, ws):
    s = old.decode().replace('\r\n','\n')
    s = HOOK.sub('',s)
    require(len(LAUNCH.findall(s)) == 1 and 'wgai-nav-active' not in s and
            not re.search(r'(?m)^[ \t]*(?:source|\.)[ \t]+.*wgai.*setup\.bash',s),
            '无法唯一识别启动入口或旧补丁，未修改启动脚本')
    line = 'source ' + str(ws/'install/local_setup.bash') + ' || exit 1\n'
    return LAUNCH.sub(lambda m:line+m[0],s).encode()

def version(p):
    return ET.parse(p).findtext('version').strip()

def prepare_env(old):
    sources = re.findall(r'(?m)^[ \t]*source[ \t]+(/[\w./-]+/setup\.bash)[ \t]*(?:#.*)?$',HOOK.sub('',old.decode()))
    require(sources and sources[0]=='/opt/ros/humble/setup.bash','未识别 Humble 基础环境')
    env = dict(HOME='/root',PATH='/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',LANG='C.UTF-8')
    for k in ('https_proxy','HTTPS_PROXY','NO_PROXY','ROS_DOMAIN_ID','RMW_IMPLEMENTATION'):
        if k in os.environ: env[k]=os.environ[k]
    raw = subprocess.check_output(['bash','--noprofile','--norc','-c',
        'set -e; for f; do source "$f" >&2; done; env -0','env',*sources],env=env)
    os.environ.clear()
    os.environ.update(dict(x.split('=',1) for x in raw.decode().split('\0') if '=' in x))

def find_source(job, v):
    for src in (HOME/'navigation2',HOME/'nav_update_20261221/navigation2',Path('/root/navigation2')):
        if not all((src/p/'CMakeLists.txt').is_file() for p in PACKAGES): continue
        if not all(version(src/p/'package.xml')==v for p in PACKAGES): continue
        if any(f.stat().st_uid or f.stat().st_mode & 0o022 or f.is_symlink()
               for p in PACKAGES for f in [src,src/p,*(src/p).rglob('*')]):
            print('跳过非 root 独占的本地源码',src)
            continue
        print('采用本地同版本源码',src)
        return src
    require(shutil.which('git'),'缺少 git，请提供同版本源码到 /home/ros/navigation2')
    src = job/'navigation2'
    print('获取官方 Navigation2 标签',v)
    run('git','clone','--depth','1','--single-branch','--branch',v,
        'https://github.com/ros-navigation/navigation2.git',src,timeout=600)
    require(get('git','-C',src,'rev-parse','HEAD') == get('git','-C',src,'rev-parse','refs/tags/'+v+'^{commit}'),
            '未匹配发行标签')
    require(all(version(src/p/'package.xml')==v for p in PACKAGES),'源码版本不符')
    return src

def build(job, ws, v, payload):
    patchdir=job/'patch'
    patchdir.mkdir()
    for name,(data,digest) in payload.items():
        b=base64.b64decode(data)
        require(hashlib.sha256(b).hexdigest()==digest,'补丁数据损坏')
        (patchdir/name).write_bytes(b)
    for f in ('test','test_global','test_lattice'):
        run('c++','-std=c++14',patchdir/(f+'.cpp'),'-o',job/f)
        run(job/f)
    src=find_source(job,v)
    run('python3',patchdir/'prepare_overlay.py',src/RPP,ws)
    os.environ['CMAKE_BUILD_PARALLEL_LEVEL']='2'
    args=['--allow-overriding',*PACKAGES] if '--allow-overriding' in get('colcon','build','--help') else []
    run('colcon','build','--executor','sequential','--packages-select',*PACKAGES,*args,
        '--cmake-args','-DCMAKE_BUILD_TYPE=Release',cwd=ws,timeout=7200)
    run('colcon','test','--executor','sequential','--packages-select',*PACKAGES,
        '--return-code-on-test-failure',cwd=ws,timeout=1800)
    run('colcon','test-result','--verbose',cwd=ws)
    setup=ws/'install/local_setup.bash'
    for p in PACKAGES:
        prefix=get('bash','-c','source "$1" >&2 && ros2 pkg prefix "$2"','check',setup,p)
        require(Path(prefix).resolve()==ws/'install'/p,'覆盖包路径不符 '+p)
        require(any((ws/'install'/p/'lib').glob('*.so')),'未生成动态库 '+p)

def active():
    return get('systemctl','is-active',UNIT)=='active'

def libraries():
    cg=get('systemctl','show','-p','ControlGroup','--value',UNIT)
    require(cg.endswith('/'+UNIT),'服务控制组异常')
    found={p:set() for p in PACKAGES}
    for proc in Path('/proc').glob('[0-9]*'):
        try:
            if not any(x.endswith(':'+cg) or ':'+cg+'/' in x for x in (proc/'cgroup').read_text().splitlines()): continue
            for line in (proc/'maps').read_text(errors='replace').splitlines():
                if '/' not in line: continue
                path=line[line.index('/'):]
                for p in PACKAGES:
                    if p[5:] in Path(path).name and '.so' in path:
                        found[p].add(path)
        except (FileNotFoundError,ProcessLookupError,PermissionError): pass
    return {p:sorted(paths) for p,paths in found.items()}

def ready(ws=None, previous=None):
    if not active(): return False
    libs=libraries()
    if not all(libs.values()): return False
    if previous and libs!=previous: return False
    if ws and any(not s.startswith(str(ws/'install'/p)+'/') or s.endswith('(deleted)')
                  for p in PACKAGES for s in libs[p]): return False
    for node in ('planner_server','controller_server','bt_navigator'):
        if 'active [3]' != get('ros2','lifecycle','get','/'+node,timeout=10).splitlines()[-1].strip(): return False
    return libs

def restart(ws=None,previous=None):
    run('systemctl','restart',UNIT,timeout=150)
    deadline=time.monotonic()+150
    stable=None
    while time.monotonic()<deadline:
        time.sleep(4)
        try:
            libs=ready(ws,previous)
            pid=get('systemctl','show','-p','MainPID','--value',UNIT)
            if libs and stable==pid and pid!='0':
                print('服务与节点正常，已加载',libs)
                return
            stable=pid if libs else None
        except (subprocess.SubprocessError,IndexError,RuntimeError) as e:
            print('等待导航服务',e)
            stable=None
    raise RuntimeError('启动后未确认两库和三个节点正常')

def backup(job,old,libs):
    atomic(job/'original.sh',old,START)
    atomic(job/'libs.json',json.dumps(libs).encode())
    for name in ('robot_full.launch.py','nav2_params_fastlio.yaml','behavior_trees'):
        f=HOME/name
        if f.is_dir(): shutil.copytree(f,job/name,symlinks=True)
        elif f.is_file(): shutil.copy2(f,job/name)

def restore(job):
    print('恢复启动脚本',job)
    old=job/'original.sh'
    require(START.read_bytes() in (old.read_bytes(),(job/'candidate.sh').read_bytes()),'启动脚本存在第三方改动，停止覆盖')
    atomic(START,old.read_bytes(),old)
    subprocess.run(['systemctl','reset-failed',UNIT],timeout=20)
    restart(previous=json.loads((job/'libs.json').read_text()))
    print('已恢复旧版本并验证服务')

def switch(job,ws,old):
    pending=ROOT/'pending'
    require(START.read_bytes()==old and active(),'编译期间服务或脚本已变化')
    atomic(pending,str(job).encode())
    try:
        atomic(START,(job/'candidate.sh').read_bytes(),job/'original.sh')
        restart(ws=ws)
        atomic(ROOT/'last',str(job).encode())
        pending.unlink()
    except BaseException as failure:
        print('切换失败', failure)
        for sig in (signal.SIGHUP,signal.SIGTERM,signal.SIGINT): signal.signal(sig,signal.SIG_IGN)
        try:
            restore(job)
        except BaseException:
            print('自动回滚未能完成验证，请保持停车，检查 robot-nav 日志和备份', job)
            raise
        pending.unlink()
        raise

def manual_launcher(ws):
    return ("""#!/usr/bin/env bash
set -eo pipefail
source /opt/ros/humble/setup.bash
source /home/lio_ws/install/setup.bash
overlay=""" + str(ws/'install') + """
source "$overlay/local_setup.bash"
for pkg in nav2_smac_planner nav2_regulated_pure_pursuit_controller; do
    actual=$(ros2 pkg prefix "$pkg")
    echo "$pkg -> $actual"
    [[ "$actual" == "$overlay/$pkg" ]] || { echo "覆盖包路径异常，取消启动" >&2; exit 1; }
done
if [[ "$#" == 1 && "$1" == --check ]]; then exit 0; fi
if [[ "$#" != 0 ]]; then echo "仅支持 --check 或无参数启动" >&2; exit 2; fi
export LIDAR_TYPE=mid360
exec ros2 launch /home/ros/robot_full.launch.py
""").encode()

def manual(payload, check):
    require(not (ROOT/'pending').exists(),'存在未完成的服务切换，请先检查旧更新记录')
    for path in (Path('/opt/ros/humble/setup.bash'), Path('/home/lio_ws/install/setup.bash'),
                 HOME/'robot_full.launch.py', HOME/'nav2_params_fastlio.yaml', HOME/'agv_state_lattice.json'):
        require(path.is_file(), '缺少文件 '+str(path))
    # Build against clean Humble packages. Only the launcher chains lio_ws.
    prepare_env(b'source /opt/ros/humble/setup.bash\n')
    for cmd in ('python3','c++','cmake','ros2','colcon','ctest'):
        require(shutil.which(cmd),'缺少命令 '+cmd)
    versions=[]
    for p in PACKAGES:
        prefix=Path(get('ros2','pkg','prefix',p))
        v=version(prefix/'share'/p/'package.xml')
        print('构建基线',p,prefix,v)
        versions.append(v)
    require(versions[0]==versions[1] and re.fullmatch(r'1\.1\.\d+',v),'需要同版本的 Humble 1.1.x 两包')
    require(shutil.disk_usage(ROOT).free>3*1024**3,'剩余空间不足 3 GiB')
    if check:
        print('手动模式预检查通过，未构建或启动 ROS')
        return
    job=Path(tempfile.mkdtemp(prefix=time.strftime('manual-%Y%m%d-%H%M%S-'),dir=ROOT))
    ws=job/'wgai_smac_rpp_ws'
    print('独立构建目录',job)
    build(job,ws,v,payload)
    launcher=manual_launcher(ws)
    candidate=job/'launch-mid360.sh'
    atomic(candidate,launcher)
    run('bash','-n',candidate)
    run('bash',candidate,'--check')
    target=ROOT/'launch-mid360.sh'
    if target.exists():
        require(target.is_file() and not target.is_symlink(),'手动启动入口异常')
        atomic(job/'previous-launch.sh',target.read_bytes())
    atomic(target,launcher)
    print('手动模式构建完成，未启动或重启 ROS。新终端执行 bash',target)

def main(payload):
    import fcntl
    require(os.geteuid()==0,'请使用 sudo bash')
    ROOT.mkdir(mode=0o755,exist_ok=True)
    require(not ROOT.is_symlink() and ROOT.stat().st_uid==0 and not ROOT.stat().st_mode & 0o022,'工作目录权限异常')
    lock=open(ROOT/'lock','a')
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    if sys.argv[1:] in (['--manual'],['--manual','--check']):
        return manual(payload,'--check' in sys.argv)
    require(sys.argv[1:] in ([],['--rollback'],['--check']),'参数支持 --check 或 --rollback')
    require(START.is_file() and not START.is_symlink() and os.access(START,os.X_OK),'启动脚本缺失或非普通可执行文件')
    require('path='+str(START)+' ' in get('systemctl','show','-p','ExecStart','--value',UNIT)
            and get('systemctl','show','-p','User','--value',UNIT) in ('root',''),'服务启动入口不匹配')
    pending=ROOT/'pending'
    if pending.exists() or '--rollback' in sys.argv:
        require('--check' not in sys.argv,'发现中断的切换，请先执行 --rollback')
        marker=pending if pending.exists() else ROOT/'last'
        require(marker.exists(),'没有可回滚的更新记录')
        job=Path(marker.read_text())
        require(job.parent==ROOT,'备份路径异常')
        prepare_env((job/'original.sh').read_bytes())
        restore(job)
        if pending.exists(): pending.unlink()
        return
    old=START.read_bytes()
    require((HOME/'nav2_params_fastlio.yaml').is_file(),'请先在新版页面重新加载当前地图')
    prepare_env(old)
    for cmd in ('python3','c++','cmake','ros2','colcon','ctest'):
        require(shutil.which(cmd),'缺少工具 '+cmd)
    versions=[]
    for p in PACKAGES:
        prefix=Path(get('ros2','pkg','prefix',p))
        v=version(prefix/'share'/p/'package.xml')
        print(p,prefix,v)
        versions.append(v)
    require(versions[0]==versions[1] and re.fullmatch(r'1\.1\.\d+',v),'需要同版本的 Humble 1.1.x 两包')
    require(shutil.disk_usage(ROOT).free>3*1024**3,'剩余空间不足 3 GiB')
    libs=ready()
    require(libs,'更新前导航节点或动态库未就绪')
    print('原服务',libs)
    if '--check' in sys.argv:
        patch(old,ROOT/'check')
        print('环境预检查通过，未切换服务')
        return
    job=Path(tempfile.mkdtemp(prefix=time.strftime('%Y%m%d-%H%M%S-'),dir=ROOT))
    ws=job/'wgai_smac_rpp_ws'
    print('备份和构建目录',job)
    candidate=patch(old,ws)
    backup(job,old,libs)
    atomic(job/'candidate.sh',candidate)
    run('bash','-n',job/'candidate.sh')
    build(job,ws,v,payload)
    require(ready(previous=libs),'旧服务状态发生变化，不切换')
    switch(job,ws,old)
    print('更新完成，未发送任何车辆运动指令。备份目录',job)

def interrupted(sig,frame):
    raise RuntimeError('更新被中断 '+str(sig))


PAYLOAD={"test_global.cpp": ["I2luY2x1ZGUgImdsb2JhbF9kZXBhcnR1cmUuaHBwIgojaW5jbHVkZSA8Y2Fzc2VydD4KI2luY2x1ZGUgPGlvc3RyZWFtPgoKc3RydWN0IFBvaW50IHtkb3VibGUgeCwgeTt9OwpzdHJ1Y3QgUG9zZSB7aW50IGhlYWRlcjsgc3RydWN0IHtQb2ludCBwb3NpdGlvbjt9IHBvc2U7fTsKc3RydWN0IFBhdGgge2ludCBoZWFkZXI7IHN0ZDo6dmVjdG9yPFBvc2U+IHBvc2VzO307CnN0cnVjdCBDaGVja2VyIHsKICBib29sIGJsb2NrZWQgPSBmYWxzZTsKICBib29sIGluQ29sbGlzaW9uKGNvbnN0IGZsb2F0ICYsIGNvbnN0IGZsb2F0ICYsIGNvbnN0IGZsb2F0ICYsIGNvbnN0IGJvb2wgJiB1bmtub3duKSB7CiAgICBhc3NlcnQoIXVua25vd24pOwogICAgcmV0dXJuIGJsb2NrZWQ7CiAgfQp9OwoKc3RydWN0IEdyaWQgewogIHN0ZDo6dmVjdG9yPHVuc2lnbmVkIGNoYXI+IGNlbGxzID0gc3RkOjp2ZWN0b3I8dW5zaWduZWQgY2hhcj4oNDAwKjQwMCk7CiAgZG91YmxlIGdldFJlc29sdXRpb24oKSBjb25zdCB7cmV0dXJuIDAuMDU7fQogIGJvb2wgd29ybGRUb01hcChkb3VibGUgeCwgZG91YmxlIHksIHVuc2lnbmVkICYgaSwgdW5zaWduZWQgJiBqKSBjb25zdCB7CiAgICBpZiAoeCA8IC0xMCB8fCB5IDwgLTEwIHx8IHggPj0gMTAgfHwgeSA+PSAxMCkge3JldHVybiBmYWxzZTt9CiAgICBpID0gc3RhdGljX2Nhc3Q8dW5zaWduZWQ+KCh4KzEwKSoyMCk7CiAgICBqID0gc3RhdGljX2Nhc3Q8dW5zaWduZWQ+KCh5KzEwKSoyMCk7CiAgICByZXR1cm4gdHJ1ZTsKICB9CiAgdm9pZCBtYXBUb1dvcmxkKHVuc2lnbmVkIGksIHVuc2lnbmVkIGosIGRvdWJsZSAmIHgsIGRvdWJsZSAmIHkpIGNvbnN0IHsKICAgIHggPSAoaSswLjUpKjAuMDUtMTA7CiAgICB5ID0gKGorMC41KSowLjA1LTEwOwogIH0KICB1bnNpZ25lZCBjaGFyIGdldENvc3QodW5zaWduZWQgaSwgdW5zaWduZWQgaikgY29uc3Qge3JldHVybiBjZWxscy5hdChpKzQwMCpqKTt9CiAgdm9pZCBwdXQoZG91YmxlIHgsIGRvdWJsZSB5LCB1bnNpZ25lZCBjaGFyIHZhbHVlID0gMjU0KSB7CiAgICB1bnNpZ25lZCBpLCBqOwogICAgYXNzZXJ0KHdvcmxkVG9NYXAoeCx5LGksaikpOwogICAgY2VsbHMuYXQoaSs0MDAqaikgPSB2YWx1ZTsKICB9Cn07CgppbnQgbWFpbigpIHsKICBjb25zdCBkb3VibGUgc3RlcCA9IHN0ZDo6YWNvcygtMS4wKS8zNjsKICBmb3IgKGRvdWJsZSBwYWQgOiB7MC4sIDAuMTV9KSB7CiAgICBjb25zdCBkb3VibGUgZnJvbnQgPSAyLjk1K3BhZCwgcmVhciA9IC0yLjU1LXBhZCwgdyA9IDEuMDUrcGFkOwogICAgY29uc3Qgc3RkOjp2ZWN0b3I8UG9pbnQ+IGJvZHl7e2Zyb250LC13fSx7ZnJvbnQsd30se3JlYXIsd30se3JlYXIsLXd9fTsKICAgIGZvciAoaW50IGJpbj0wOyBiaW48NzI7ICsrYmluKSB7CiAgICAgIGZvciAoZG91YmxlIHNpZ24gOiB7LTEuLDEufSkgewogICAgICAgIGNvbnN0IGRvdWJsZSB5YXcgPSBzdGQ6OnJlbWFpbmRlcihiaW4qc3RlcCtzaWduKi4wMzcsIDIqc3RkOjphY29zKC0xLjApKTsKICAgICAgICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogICAgICAgIEdyaWQgZ3JpZDsKICAgICAgICBDaGVja2VyIGNoZWNrZXI7CiAgICAgICAgd2dhaTo6RGVwYXJ0dXJlIGQ7CiAgICAgICAgYXV0byBwdXQgPSBbJl0oZG91YmxlIHgsZG91YmxlIHksdW5zaWduZWQgY2hhciBjb3N0KSB7CiAgICAgICAgICBncmlkLnB1dCh4KmMteSpzLHgqcyt5KmMsY29zdCk7CiAgICAgICAgfTsKICAgICAgICBhdXRvIGFsbG93ZWQgPSBbJl0oZG91YmxlIGRpc3RhbmNlKSB7CiAgICAgICAgICByZXR1cm4gd2dhaTo6ZmluZERlcGFydHVyZShncmlkLGJvZHksMCwwLHlhdyxkaXN0YW5jZSpjLGRpc3RhbmNlKnMsYmluLHN0ZXAsY2hlY2tlcixkKTsKICAgICAgICB9OwogICAgICAgIGFzc2VydCghYWxsb3dlZCg2KSk7ICAvLyBubyBldmlkZW5jZSBmb3Igb3ZlcnJpZGluZyBhIHJlamVjdGVkIHN0YXJ0CiAgICAgICAgcHV0KHJlYXIrLjE1LHNpZ24qKHctLjA2KSwyNTQpOwogICAgICAgIGNvbnN0IGF1dG8gb3JpZ2luYWwgPSBncmlkLmNlbGxzOwogICAgICAgIGFzc2VydChhbGxvd2VkKDYpICYmIGQuc3RyYWlnaHQgPiAuMTUgJiYgZC5zdHJhaWdodCA8IDEuKTsKICAgICAgICBhc3NlcnQoZ3JpZC5jZWxscyA9PSBvcmlnaW5hbCk7CiAgICAgICAgUGF0aCBwYXRoezEyLHt7MTIse3tkLngsZC55fX19LHsxMix7e2QueCsuMSpjLGQueSsuMSpzfX19fX07CiAgICAgICAgUG9zZSBzdGFydHs1LHt7MCwwfX19OwogICAgICAgIFBhdGggcmV2ZXJzZSA9IHBhdGg7CiAgICAgICAgcmV2ZXJzZS5wb3Nlcy5iYWNrKCkucG9zZS5wb3NpdGlvbiA9IHtkLngtLjEqYyxkLnktLjEqc307CiAgICAgICAgYXNzZXJ0KCF3Z2FpOjpwcmVwZW5kRGVwYXJ0dXJlKHJldmVyc2Usc3RhcnQsZCx5YXcsLjA1KSk7CiAgICAgICAgUGF0aCBlbXB0eXsxMix7fX07CiAgICAgICAgYXNzZXJ0KCF3Z2FpOjpwcmVwZW5kRGVwYXJ0dXJlKGVtcHR5LHN0YXJ0LGQseWF3LC4wNSkpOwogICAgICAgIGFzc2VydCh3Z2FpOjpwcmVwZW5kRGVwYXJ0dXJlKHBhdGgsc3RhcnQsZCx5YXcsLjA1KSk7CiAgICAgICAgYXNzZXJ0KHBhdGgucG9zZXMuZnJvbnQoKS5wb3NlLnBvc2l0aW9uLnggPT0gMCAmJiBwYXRoLnBvc2VzLmZyb250KCkuaGVhZGVyID09IDEyKTsKICAgICAgICBmb3IgKHNpemVfdCBpPTE7IGkrMTxwYXRoLnBvc2VzLnNpemUoKTsgKytpKSB7CiAgICAgICAgICBjb25zdCBhdXRvICYgYSA9IHBhdGgucG9zZXNbaS0xXS5wb3NlLnBvc2l0aW9uOwogICAgICAgICAgY29uc3QgYXV0byAmIGIgPSBwYXRoLnBvc2VzW2ldLnBvc2UucG9zaXRpb247CiAgICAgICAgICBhc3NlcnQoKGIueC1hLngpKmMrKGIueS1hLnkpKnMgPiAwICYmIHN0ZDo6aHlwb3QoYS54LWIueCxhLnktYi55KSA8IC4wNTAwMDEpOwogICAgICAgIH0KICAgICAgICBhc3NlcnQoIWFsbG93ZWQoLTYpICYmICFhbGxvd2VkKC4xKSk7CiAgICAgICAgY2hlY2tlci5ibG9ja2VkID0gdHJ1ZTsKICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIGNoZWNrZXIuYmxvY2tlZCA9IGZhbHNlOwogICAgICAgIGZvciAoUG9pbnQgb2JzdGFjbGUgOiBzdGQ6OnZlY3RvcjxQb2ludD57e3JlYXIrLjEsMH0se3JlYXIrLjE1LHNpZ24qKC41NStwYWQpfSwKICAgICAgICAgIHswLDB9LHstMSxzaWduKih3LS4wNSl9LHtmcm9udCsuMSwwfSx7ZnJvbnQrLjUsMH19KSB7CiAgICAgICAgICBncmlkLmNlbGxzID0gb3JpZ2luYWw7CiAgICAgICAgICBwdXQob2JzdGFjbGUueCxvYnN0YWNsZS55LDI1NCk7CiAgICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIH0KICAgICAgICBncmlkLmNlbGxzID0gb3JpZ2luYWw7CiAgICAgICAgcHV0KGZyb250Ky4xLDAsMjU1KTsKICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIGdyaWQuY2VsbHMgPSBvcmlnaW5hbDsKICAgICAgICBwdXQoLjE1LDAsMjUzKTsKICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIGdyaWQuY2VsbHMgPSBvcmlnaW5hbDsKICAgICAgICBhdXRvIHdyb25nID0gYm9keTsKICAgICAgICB3cm9uZ1sxXS54ICs9IC4yOwogICAgICAgIGFzc2VydCghd2dhaTo6ZmluZERlcGFydHVyZShncmlkLHdyb25nLDAsMCx5YXcsNipjLDYqcyxiaW4sc3RlcCxjaGVja2VyLGQpKTsKICAgICAgICBhc3NlcnQoIXdnYWk6OmZpbmREZXBhcnR1cmUoZ3JpZCxib2R5LDksOSx5YXcsOSs2KmMsOSs2KnMsYmluLHN0ZXAsY2hlY2tlcixkKSk7CiAgICAgIH0KICAgIH0KICB9CiAgc3RkOjpjb3V0IDw8ICJQQVNTIDI4OCBmb3J3YXJkIGRlcGFydHVyZXMsIHN3ZXB0IG9ic3RhY2xlcywgam9pbiwgcmV2ZXJzZSBhbmQgZmFpbHVyZSBjYXNlc1xuIjsKICByZXR1cm4gMDsKfQo=", "ce3f29436210adfebc1338e634e5982455e693f9c72cd06a1b92093bde78e0c2"], "test.cpp": ["I2luY2x1ZGUgImZvcndhcmRfdGFpbC5ocHAiCiNpbmNsdWRlIDxjYXNzZXJ0PgojaW5jbHVkZSA8dmVjdG9yPgoKc3RydWN0IFBvaW50IHtkb3VibGUgeCwgeTt9Owp1c2luZyBCb2R5ID0gc3RkOjp2ZWN0b3I8UG9pbnQ+OwoKaW50IG1haW4oKQp7CiAgZm9yIChkb3VibGUgcGFkIDogezAuMCwgMC4wMSwgMC4xNX0pIHsKICAgIGNvbnN0IGRvdWJsZSBmcm9udCA9IDIuOTUgKyBwYWQsIGJhY2sgPSAtMi41NSAtIHBhZCwgdyA9IDEuMDUgKyBwYWQ7CiAgICBCb2R5IHJlY3R7e2Zyb250LCAtd30sIHtmcm9udCwgd30sIHtiYWNrLCB3fSwge2JhY2ssIC13fX07CiAgICBmb3IgKGRvdWJsZSB2eCA6IHswLjAsIC0wLjI1LCBzdGQ6Om5hbigiIil9KSB7CiAgICAgIGNvbnN0IGF1dG8gY3VycmVudCA9IHdnYWk6OnByZWRpY3Rpb24ocmVjdCwgdngpOwogICAgICBhc3NlcnQoY3VycmVudC5zaXplKCkgPT0gNCAmJiBjdXJyZW50WzJdLnkgPT0gdyAmJiBjdXJyZW50WzNdLnggPT0gYmFjayk7CiAgICB9CiAgICBjb25zdCBhdXRvIHAgPSB3Z2FpOjpwcmVkaWN0aW9uKHJlY3QsIDAuMDEpOwogICAgYXNzZXJ0KHAuc2l6ZSgpID09IDYgJiYgcFswXS54ID09IGZyb250ICYmIHBbMV0ueSA9PSB3KTsKICAgIGFzc2VydChzdGQ6OmFicyhwWzJdLnggKyB3KSA8IDFlLTYgJiYgcFsyXS55ID09IHcgJiYgcFs1XS55ID09IC13KTsKICAgIGFzc2VydChwWzNdLnggPT0gYmFjayAmJiBwWzRdLnggPT0gYmFjayk7CiAgICBhc3NlcnQoc3RkOjphYnMocFszXS55IC0gMC41NSAtIHBhZCkgPCAxZS02ICYmIHBbNF0ueSA9PSAtcFszXS55KTsKICAgIHJlY3RbM10ueCAtPSAwLjE7CiAgICBhc3NlcnQod2dhaTo6cHJlZGljdGlvbihyZWN0LCAwLjEpLnNpemUoKSA9PSA0KTsKICAgIHJlY3QucG9wX2JhY2soKTsKICAgIGFzc2VydCh3Z2FpOjpwcmVkaWN0aW9uKHJlY3QsIDAuMSkuc2l6ZSgpID09IDMpOwogIH0KfQo=", "d4e771723f3971168b16dfdca0ecadd1af50810f303dc3fa98c75da030106f08"], "test_lattice.cpp": ["I2luY2x1ZGUgImxhdHRpY2Vfc3dlZXAuaHBwIgojaW5jbHVkZSA8Y2Fzc2VydD4KI2luY2x1ZGUgPGlvc3RyZWFtPgpzdHJ1Y3QgUG9pbnQge2RvdWJsZSB4LHk7fTsKc3RydWN0IE1hcCB7CiAgc3RkOjp2ZWN0b3I8dW5zaWduZWQgY2hhcj4gZGF0YT1zdGQ6OnZlY3Rvcjx1bnNpZ25lZCBjaGFyPig0MDAwMCwwKTsKICBpbnQgZ2V0U2l6ZUluQ2VsbHNYKCkgY29uc3Qge3JldHVybiAyMDA7fQogIGludCBnZXRTaXplSW5DZWxsc1koKSBjb25zdCB7cmV0dXJuIDIwMDt9CiAgZG91YmxlIGdldFJlc29sdXRpb24oKSBjb25zdCB7cmV0dXJuIC4wNTt9CiAgY29uc3QgdW5zaWduZWQgY2hhciAqIGdldENoYXJNYXAoKSBjb25zdCB7cmV0dXJuIGRhdGEuZGF0YSgpO30KfTsKaW50IG1haW4oKQp7CiAgTWFwIG1hcDsKICBzdGQ6OnZlY3RvcjxQb2ludD4gZnB7ezMuMTAsLTEuMjB9LHszLjEwLDEuMjB9LHstMi43MCwxLjIwfSx7LTIuNzAsLTEuMjB9fTsKICBjb25zdCBkb3VibGUgZGVnPTMuMTQxNTkyNjUzNTg5NzkzLzE4MDsKICBtYXAuZGF0YVsxNDkqMjAwKzEwMF09MjU0OwogIHdnYWk6OkxhdHRpY2VTd2VlcCB0dXJuKG1hcCxmcCwuMzAsLjUwKTsKICBhc3NlcnQodHVybi5hbGxvd3NSZXZlcnNlKDIuKSAmJiAhdHVybi5hbGxvd3NSZXZlcnNlKDMuMDMpKTsKICB3Z2FpOjpMYXR0aWNlU3dlZXAgZXh0ZW5kZWQobWFwLGZwLC4zMCwuNTAsMTAuKTsKICBhc3NlcnQoZXh0ZW5kZWQuYWxsb3dzUmV2ZXJzZSgzLjAzKSAmJiAhZXh0ZW5kZWQuYWxsb3dzUmV2ZXJzZSgxMC4xKSk7CiAgYXNzZXJ0KGV4dGVuZGVkLnRyYXZlbCgwLDAsLjgsLjgpPT0wICYmIGV4dGVuZGVkLnRyYXZlbCgwLC0uNCwwLC40KTwwKTsKICBhc3NlcnQodHVybi52YWxpZCgxMDAsMTAwLDAsMCwwLDMqZGVnKSk7CiAgYXNzZXJ0KCF0dXJuLnZhbGlkKDEwMCwxMDAsMCwwLDAsOTAqZGVnKSk7CiAgYXNzZXJ0KHR1cm4udmFsaWQoMTAwLDEwMCwxNzkqZGVnLDAsMCwtMTc4KmRlZykpOwogIG1hcC5kYXRhLmFzc2lnbig0MDAwMCwwKTsKICBtYXAuZGF0YVsxMzcqMjAwKzE1Ml09MjU0OwogIHdnYWk6OkxhdHRpY2VTd2VlcCBjb3JuZXIobWFwLGZwLC4zMCwuNTApOwogIGFzc2VydCghY29ybmVyLnZhbGlkKDEwMCwxMDAsMCwwLDAsMTIqZGVnKSk7CiAgYXNzZXJ0KGNvcm5lci52YWxpZCgxMDAsMTAwLDAsMCwwLC0xMipkZWcpKTsKICBtYXAuZGF0YS5hc3NpZ24oNDAwMDAsMCk7CiAgbWFwLmRhdGFbMTMyKjIwMCsxMDBdPTI1NTsKICB3Z2FpOjpMYXR0aWNlU3dlZXAgc2hpZnQobWFwLGZwLC4zMCwuNTApOwogIGFzc2VydCghc2hpZnQudmFsaWQoMTAwLDEwMCwwLDAsLjIsMCkpOwogIGFzc2VydChzaGlmdC52YWxpZCgxMDAsMTAwLDAsMCwtLjIsMCkpOwogIGFzc2VydChzaGlmdC52YWxpZCgxMDAsMTAwLDAsLjQwLDAsMCkpOwogIGFzc2VydCghc2hpZnQudmFsaWQoMTAwLDEsMCwwLC0uMiwwKSk7CiAgbWFwLmRhdGEuYXNzaWduKDQwMDAwLDApOwogIG1hcC5kYXRhWzE0OCoyMDArMTQ4XT0yNTQ7CiAgd2dhaTo6TGF0dGljZVN3ZWVwIGFyYyhtYXAsZnAsLjMwLC41MCk7CiAgYXNzZXJ0KCFhcmMudmFsaWQoMTAwLDEwMCwwLDAsMCw5MCpkZWcpKTsKICBzdGQ6OmNvdXQ8PCJQQVNTIHNpZ25lZCB0dXJuLCBpbnRlcm1lZGlhdGUgY29sbGlzaW9uLCB3cmFwLCBsYXRlcmFsIG1hcmdpbiwgdW5rbm93biwgYm91bmRhcnlcbiI7Cn0K", "f015d043f96f02c6f877588bfe189ad5f20038d616328f975af712ade253f299"], "prepare_overlay.py": ["IiIiQ3JlYXRlIGEgc2VwYXJhdGUgSHVtYmxlIFNtYWMgKyBSUFAgb3ZlcmxheS4gTmV2ZXIgbW9kaWZ5IHRoZSBzdXBwbGllZCBwYWNrYWdlLiIiIgppbXBvcnQgYXJncGFyc2UKZnJvbSBwYXRobGliIGltcG9ydCBQYXRoCmltcG9ydCByZQppbXBvcnQgc2h1dGlsCmltcG9ydCB4bWwuZXRyZWUuRWxlbWVudFRyZWUgYXMgRVQKClNNQUMgPSAibmF2Ml9zbWFjX3BsYW5uZXIiClBBQ0tBR0UgPSAibmF2Ml9yZWd1bGF0ZWRfcHVyZV9wdXJzdWl0X2NvbnRyb2xsZXIiCk5BTUUgPSAicmVndWxhdGVkX3B1cmVfcHVyc3VpdF9jb250cm9sbGVyIgoKCmRlZiBvbmNlKHNvdXJjZSwgb2xkLCBuZXcpOgogICAgaWYgc291cmNlLmNvdW50KG9sZCkgIT0gMToKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJVbnN1cHBvcnRlZCBOYXYyIHNvdXJjZSBvciBhbHJlYWR5IHBhdGNoZWQ6ICIgKyBvbGQpCiAgICByZXR1cm4gc291cmNlLnJlcGxhY2Uob2xkLCBuZXcpCgoKZGVmIHBhdGNoX3NtYWMoc291cmNlKToKICAgIGlmIEVULnBhcnNlKHNvdXJjZSAvICJwYWNrYWdlLnhtbCIpLmZpbmR0ZXh0KCJuYW1lIikgIT0gU01BQzoKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJFeHBlY3RlZCBzaWJsaW5nIHBhY2thZ2UgIiArIFNNQUMpCiAgICBpbXBsID0gKHNvdXJjZSAvICJzcmMvc21hY19wbGFubmVyX2h5YnJpZC5jcHAiKS5yZWFkX3RleHQoZW5jb2Rpbmc9InV0Zi04IikKICAgIGlmICJ3Z2FpOjoiIGluIGltcGwgb3IgaW1wbC5jb3VudCgiX2Ffc3Rhci0+c2V0U3RhcnQoIikgIT0gMToKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJVbmV4cGVjdGVkIG9yIHBhdGNoZWQgU21hYyBzb3VyY2UiKQogICAgaW1wbCA9IGltcGwucmVwbGFjZSgiI2luY2x1ZGUiLCAnI2luY2x1ZGUgImdsb2JhbF9kZXBhcnR1cmUuaHBwIlxuI2luY2x1ZGUnLCAxKQogICAgaW1wbCA9IG9uY2UoaW1wbCwgJyAgX2Ffc3Rhci0+c2V0U3RhcnQobXhfc3RhcnQsIG15X3N0YXJ0LCBzdGFydF9vcmllbnRhdGlvbl9iaW5faW50KTsnLCAnJycgIHdnYWk6OkRlcGFydHVyZSBkZXBhcnR1cmU7CiAgY29uc3QgZG91YmxlIGluaXRpYWxfeWF3ID0gdGYyOjpnZXRZYXcoc3RhcnQucG9zZS5vcmllbnRhdGlvbik7CiAgY29uc3QgYm9vbCB0YWlsX3N0YXJ0ID0gX2NvbGxpc2lvbl9jaGVja2VyLmluQ29sbGlzaW9uKAogICAgc3RhdGljX2Nhc3Q8ZmxvYXQ+KG14X3N0YXJ0KSwgc3RhdGljX2Nhc3Q8ZmxvYXQ+KG15X3N0YXJ0KSwKICAgIHN0YXRpY19jYXN0PGZsb2F0PihzdGFydF9vcmllbnRhdGlvbl9iaW5faW50KSwgX2FsbG93X3Vua25vd24pOwogIGlmICh0YWlsX3N0YXJ0KSB7CiAgICBpZiAoX2Nvc3RtYXBfZG93bnNhbXBsZXIgfHwgX2Nvc3RtYXBfcm9zLT5nZXRVc2VSYWRpdXMoKSB8fAogICAgICAhd2dhaTo6ZmluZERlcGFydHVyZSgKICAgICAgICAqY29zdG1hcCwgX2Nvc3RtYXBfcm9zLT5nZXRSb2JvdEZvb3RwcmludCgpLAogICAgICAgIHN0YXJ0LnBvc2UucG9zaXRpb24ueCwgc3RhcnQucG9zZS5wb3NpdGlvbi55LCBpbml0aWFsX3lhdywKICAgICAgICBnb2FsLnBvc2UucG9zaXRpb24ueCwgZ29hbC5wb3NlLnBvc2l0aW9uLnksCiAgICAgICAgc3RhcnRfb3JpZW50YXRpb25fYmluX2ludCwgX2FuZ2xlX2Jpbl9zaXplLCBfY29sbGlzaW9uX2NoZWNrZXIsIGRlcGFydHVyZSkpCiAgICB7CiAgICAgIFJDTENQUF9XQVJOKF9sb2dnZXIsICJTdGFydGluZyBwb2ludCBpbiBsZXRoYWwgc3BhY2U6IG5vIHZlcmlmaWVkIGZvcndhcmQgZGVwYXJ0dXJlIik7CiAgICAgIHJldHVybiBuYXZfbXNnczo6bXNnOjpQYXRoe307CiAgICB9CiAgICBteF9zdGFydCA9IGRlcGFydHVyZS5teDsKICAgIG15X3N0YXJ0ID0gZGVwYXJ0dXJlLm15OwogIH0KICBfYV9zdGFyLT5zZXRTdGFydChteF9zdGFydCwgbXlfc3RhcnQsIHN0YXJ0X29yaWVudGF0aW9uX2Jpbl9pbnQpOycnJykKICAgIGltcGwgPSBvbmNlKGltcGwsICcgICAgcG9zZS5wb3NlID0gc3RhcnQucG9zZTsnLCAnJycgICAgaWYgKHRhaWxfc3RhcnQpIHtyZXR1cm4gcGxhbjt9CiAgICBwb3NlLnBvc2UgPSBzdGFydC5wb3NlOycnJykKICAgIGFuY2hvciA9ICcgIC8vIFB1Ymxpc2ggcmF3IHBhdGggZm9yIGRlYnVnXG4gIGlmIChfcmF3X3BsYW5fcHVibGlzaGVyJwogICAgaW1wbCA9IG9uY2UoaW1wbCwgYW5jaG9yLCAnJycgIGlmICh0YWlsX3N0YXJ0KSB7CiAgICBpZiAoIXdnYWk6OnByZXBlbmREZXBhcnR1cmUocGxhbiwgc3RhcnQsIGRlcGFydHVyZSwgaW5pdGlhbF95YXcsIGNvc3RtYXAtPmdldFJlc29sdXRpb24oKSkpIHsKICAgICAgUkNMQ1BQX1dBUk4oX2xvZ2dlciwgIlJlamVjdGVkIGRpc2Nvbm5lY3RlZCBvciByZXZlcnNpbmcgZGVwYXJ0dXJlIik7CiAgICAgIHBsYW4ucG9zZXMuY2xlYXIoKTsKICAgICAgcmV0dXJuIHBsYW47CiAgICB9CiAgICBSQ0xDUFBfSU5GTyhfbG9nZ2VyLCAiVmVyaWZpZWQgZm9yd2FyZCB0YWlsIGRlcGFydHVyZSB0byAoJS4zZiwgJS4zZikiLAogICAgICBkZXBhcnR1cmUueCwgZGVwYXJ0dXJlLnkpOwogIH0KCicnJyArIGFuY2hvcikKICAgIHJldHVybiBvbmNlKGltcGwsICdpZiAoX3Ntb290aGVyICYmIG51bV9pdGVyYXRpb25zID4gMSknLAogICAgICAgICAgICAgICAgJ2lmICghdGFpbF9zdGFydCAmJiBfc21vb3RoZXIgJiYgbnVtX2l0ZXJhdGlvbnMgPiAxKScpCgoKZGVmIHBhdGNoX2xhdHRpY2Uoc291cmNlKToKICAgIG5vZGUgPSAoc291cmNlIC8gInNyYy9ub2RlX2xhdHRpY2UuY3BwIikucmVhZF90ZXh0KGVuY29kaW5nPSJ1dGYtOCIpCiAgICBwbHVnaW4gPSAoc291cmNlIC8gInNyYy9zbWFjX3BsYW5uZXJfbGF0dGljZS5jcHAiKS5yZWFkX3RleHQoZW5jb2Rpbmc9InV0Zi04IikKICAgIGlmICdsYXR0aWNlX3N3ZWVwLmhwcCcgaW4gbm9kZSArIHBsdWdpbjoKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJTbWFjIGxhdHRpY2UgYWxyZWFkeSBwYXRjaGVkIikKICAgIG5vZGUgPSBvbmNlKG5vZGUsICJuYW1lc3BhY2UgbmF2Ml9zbWFjX3BsYW5uZXJcbnsiLCAnJycjaW5jbHVkZSAibGF0dGljZV9zd2VlcC5ocHAiCmNvbnN0IHdnYWk6OkxhdHRpY2VTd2VlcCAqICYgd2dhaTo6YWN0aXZlU3dlZXAoKQp7CiAgc3RhdGljIHRocmVhZF9sb2NhbCBjb25zdCB3Z2FpOjpMYXR0aWNlU3dlZXAgKiBjdXJyZW50ID0gbnVsbHB0cjsKICByZXR1cm4gY3VycmVudDsKfQoKbmFtZXNwYWNlIG5hdjJfc21hY19wbGFubmVyCnsnJycpCiAgICAjIFByb2plY3RlZCBoZWFkaW5nIGlzIGFscmVhZHkgY29ycmVjdGVkIGZvciByZXZlcnNlIHByaW1pdGl2ZXMuCiAgICBhbmNob3IgPSAiICAgIGluZGV4ID0gTm9kZUxhdHRpY2U6OmdldEluZGV4KCIKICAgIGxvb3AgPSAiICAgIGNvbnN0IE1vdGlvblBvc2UgJiBlbmRfcG9zZSA9IG1vdGlvbl9wcmltaXRpdmVzW2ldLT5wb3Nlcy5iYWNrKCk7IgogICAgbm9kZSA9IG9uY2Uobm9kZSwgbG9vcCwgJycnICAgIGNvbnN0IGF1dG8gKiBzd2VlcCA9IHdnYWk6OmFjdGl2ZVN3ZWVwKCk7CicnJyArIGxvb3ApCiAgICBub2RlID0gb25jZShub2RlLCBhbmNob3IsICcnJyAgICBpZiAoc3dlZXApIHsKICAgICAgY29uc3QgZG91YmxlIHRyYXZlbCA9IHdnYWk6OkxhdHRpY2VTd2VlcDo6dHJhdmVsKAogICAgICAgIG1vdGlvbl90YWJsZS5nZXRBbmdsZUZyb21CaW4odGhpcy0+cG9zZS50aGV0YSksIGVuZF9wb3NlLl94LCBlbmRfcG9zZS5feSwKICAgICAgICBtb3Rpb25fcHJpbWl0aXZlc1tpXS0+dHJhamVjdG9yeV9sZW5ndGgpOwogICAgICBpZiAodHJhdmVsIDwgMC4pIHsKICAgICAgICBkb3VibGUgcmV2ZXJzZSA9IC10cmF2ZWw7CiAgICAgICAgLy8gQSBzaWRld2F5cyBtb3Rpb24gb3IgYSBzcGluIGRvZXMgbm90IHJlc2V0IHRoZSBQTEMgb2RvbWV0cnkgbGltaXQuCiAgICAgICAgTm9kZVB0ciBjdXJzb3IgPSB0aGlzOwogICAgICAgIHdoaWxlIChjdXJzb3ItPnBhcmVudCAmJiBzd2VlcC0+YWxsb3dzUmV2ZXJzZShyZXZlcnNlKSkgewogICAgICAgICAgYXV0byAqIHByaW9yID0gY3Vyc29yLT5nZXRNb3Rpb25QcmltaXRpdmUoKTsKICAgICAgICAgIGlmICghcHJpb3IpIHticmVhazt9CiAgICAgICAgICBjb25zdCBhdXRvICYgbGFzdCA9IHByaW9yLT5wb3Nlcy5iYWNrKCk7CiAgICAgICAgICBjb25zdCBkb3VibGUgZGlzdGFuY2UgPSB3Z2FpOjpMYXR0aWNlU3dlZXA6OnRyYXZlbCgKICAgICAgICAgICAgbW90aW9uX3RhYmxlLmdldEFuZ2xlRnJvbUJpbihjdXJzb3ItPnBhcmVudC0+cG9zZS50aGV0YSksCiAgICAgICAgICAgIGxhc3QuX3gsIGxhc3QuX3ksIHByaW9yLT50cmFqZWN0b3J5X2xlbmd0aCk7CiAgICAgICAgICBpZiAoZGlzdGFuY2UgPiAwLikge2JyZWFrO30KICAgICAgICAgIHJldmVyc2UgLT0gZGlzdGFuY2U7CiAgICAgICAgICBjdXJzb3IgPSBjdXJzb3ItPnBhcmVudDsKICAgICAgICB9CiAgICAgICAgaWYgKCFzd2VlcC0+YWxsb3dzUmV2ZXJzZShyZXZlcnNlKSkge2NvbnRpbnVlO30KICAgICAgfQogICAgfQogICAgaWYgKHN3ZWVwICYmICFzd2VlcC0+dmFsaWQoCiAgICAgICAgdGhpcy0+cG9zZS54LCB0aGlzLT5wb3NlLnksIG1vdGlvbl90YWJsZS5nZXRBbmdsZUZyb21CaW4odGhpcy0+cG9zZS50aGV0YSksCiAgICAgICAgZW5kX3Bvc2UuX3gsIGVuZF9wb3NlLl95LCBtb3Rpb25fdGFibGUuZ2V0QW5nbGVGcm9tQmluKG1vdGlvbl9wcm9qZWN0aW9uLnRoZXRhKSkpCiAgICB7CiAgICAgIGNvbnRpbnVlOwogICAgfQoKJycnICsgYW5jaG9yKQogICAgcGx1Z2luID0gcGx1Z2luLnJlcGxhY2UoIiNpbmNsdWRlIiwgJyNpbmNsdWRlICJsYXR0aWNlX3N3ZWVwLmhwcCJcbiNpbmNsdWRlIDxtZW1vcnk+XG4jaW5jbHVkZScsIDEpCiAgICBwbHVnaW4gPSBvbmNlKHBsdWdpbiwgIiAgX25hbWUgPSBuYW1lOyIsICcnJyAgX25hbWUgPSBuYW1lOwogIGlmIChuYW1lID09ICJNYW5ldXZlckxhdHRpY2UiKSB7CiAgICBuYXYyX3V0aWw6OmRlY2xhcmVfcGFyYW1ldGVyX2lmX25vdF9kZWNsYXJlZCgKICAgICAgbm9kZSwgbmFtZSArICIuc2hpZnRfbWFyZ2luX20iLCByY2xjcHA6OlBhcmFtZXRlclZhbHVlKDAuMzApKTsKICAgIG5hdjJfdXRpbDo6ZGVjbGFyZV9wYXJhbWV0ZXJfaWZfbm90X2RlY2xhcmVkKAogICAgICBub2RlLCBuYW1lICsgIi50dXJuX21hcmdpbl9tIiwgcmNsY3BwOjpQYXJhbWV0ZXJWYWx1ZSgwLjUwKSk7CiAgICBuYXYyX3V0aWw6OmRlY2xhcmVfcGFyYW1ldGVyX2lmX25vdF9kZWNsYXJlZCgKICAgICAgbm9kZSwgbmFtZSArICIucmV2ZXJzZV9saW1pdF9tIiwgcmNsY3BwOjpQYXJhbWV0ZXJWYWx1ZSgyLjApKTsKICAgIFJDTENQUF9JTkZPKF9sb2dnZXIsICJNYW5ldXZlckxhdHRpY2Ugc2lnbmVkIHN3ZWVwIHYxIGVuYWJsZWQiKTsKICB9JycnKQogICAgIyBSZWFkIHRoZSBwYXJhbWV0ZXIgc25hcHNob3QgYmVmb3JlIHRha2luZyBwbGFubmVyIGxvY2tzLCBzaW5jZSBhIFJPUwogICAgIyBwYXJhbWV0ZXIgY2FsbGJhY2sgdGFrZXMgdGhlbSBpbiBwYXJhbWV0ZXIgLT4gcGxhbm5lciBvcmRlci4KICAgIGFuY2hvciA9ICIgIHN0ZDo6bG9ja19ndWFyZDxzdGQ6Om11dGV4PiBsb2NrX3JlaW5pdChfbXV0ZXgpO1xuICBzdGVhZHlfY2xvY2s6OnRpbWVfcG9pbnQgYSA9IHN0ZWFkeV9jbG9jazo6bm93KCk7IgogICAgcGx1Z2luID0gb25jZShwbHVnaW4sIGFuY2hvciwgJycnICBzdGQ6OnZlY3RvcjxyY2xjcHA6OlBhcmFtZXRlcj4gbGltaXRzOwogIGlmIChfbmFtZSA9PSAiTWFuZXV2ZXJMYXR0aWNlIikgewogICAgYXV0byBvd25lciA9IF9ub2RlLmxvY2soKTsKICAgIGlmICghb3duZXIpIHt0aHJvdyBzdGQ6OnJ1bnRpbWVfZXJyb3IoIlBsYW5uZXIgbm9kZSB1bmF2YWlsYWJsZSIpO30KICAgIGxpbWl0cyA9IG93bmVyLT5nZXRfcGFyYW1ldGVycyh7CiAgICAgIF9uYW1lICsgIi5zaGlmdF9tYXJnaW5fbSIsIF9uYW1lICsgIi50dXJuX21hcmdpbl9tIiwgX25hbWUgKyAiLnJldmVyc2VfbGltaXRfbSJ9KTsKICAgIGlmIChsaW1pdHMuc2l6ZSgpICE9IDMpIHt0aHJvdyBzdGQ6OnJ1bnRpbWVfZXJyb3IoIk1pc3Npbmcgc3dlZXAgcGFyYW1ldGVycyIpO30KICB9CicnJyArIGFuY2hvcikKICAgIGFuY2hvciA9ICIgIHN0ZDo6dW5pcXVlX2xvY2s8bmF2Ml9jb3N0bWFwXzJkOjpDb3N0bWFwMkQ6Om11dGV4X3Q+IGxvY2soKihfY29zdG1hcC0+Z2V0TXV0ZXgoKSkpOyIKICAgIHBsdWdpbiA9IG9uY2UocGx1Z2luLCBhbmNob3IsIGFuY2hvciArICcnJwogIHN0ZDo6dW5pcXVlX3B0cjx3Z2FpOjpMYXR0aWNlU3dlZXA+IHN3ZWVwOwogIGlmICghbGltaXRzLmVtcHR5KCkpIHsKICAgIHN3ZWVwID0gc3RkOjptYWtlX3VuaXF1ZTx3Z2FpOjpMYXR0aWNlU3dlZXA+KAogICAgICAqX2Nvc3RtYXAsIF9jb3N0bWFwX3Jvcy0+Z2V0Um9ib3RGb290cHJpbnQoKSwKICAgICAgbGltaXRzWzBdLmFzX2RvdWJsZSgpLCBsaW1pdHNbMV0uYXNfZG91YmxlKCksIGxpbWl0c1syXS5hc19kb3VibGUoKSk7CiAgfQogIHdnYWk6OlN3ZWVwU2NvcGUgc3dlZXBfc2NvcGUoc3dlZXAuZ2V0KCkpOycnJykKICAgIHJldHVybiBub2RlLCBwbHVnaW4KCgpkZWYgcHJlcGFyZShzb3VyY2UsIHdvcmtzcGFjZSk6CiAgICBpZiBFVC5wYXJzZShzb3VyY2UgLyAicGFja2FnZS54bWwiKS5maW5kdGV4dCgibmFtZSIpICE9IFBBQ0tBR0U6CiAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiRXhwZWN0ZWQgIiArIFBBQ0tBR0UpCiAgICBpZiBzb3VyY2UgPT0gd29ya3NwYWNlIG9yIHNvdXJjZSBpbiB3b3Jrc3BhY2UucGFyZW50cyBvciB3b3Jrc3BhY2UuZXhpc3RzKCk6CiAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiQ2hvb3NlIGEgbmV3IHdvcmtzcGFjZSBvdXRzaWRlIHRoZSBvcmlnaW5hbCBwYWNrYWdlIikKICAgIGNwcCA9IFBhdGgoInNyYyIsIE5BTUUgKyAiLmNwcCIpCiAgICBocHAgPSBQYXRoKCJpbmNsdWRlIiwgUEFDS0FHRSwgTkFNRSArICIuaHBwIikKICAgIGltcGwgPSAoc291cmNlIC8gY3BwKS5yZWFkX3RleHQoZW5jb2Rpbmc9InV0Zi04IikKICAgIGRlY2wgPSAoc291cmNlIC8gaHBwKS5yZWFkX3RleHQoZW5jb2Rpbmc9InV0Zi04IikKICAgIGlmICJ3Z2FpOjpwcmVkaWN0aW9uIiBpbiBpbXBsIG9yIGltcGwuY291bnQoImluQ29sbGlzaW9uKCIpICE9IDM6CiAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiVW5leHBlY3RlZCBjb2xsaXNpb24gY2hlY2sgbGF5b3V0IikKICAgICMgRXh0ZXJuYWwgY2FsbGVycyB3aXRob3V0IGEgc2lnbmVkIHZlbG9jaXR5IHJldGFpbiB0aGUgZnVsbCBmb290cHJpbnQuCiAgICBzaWduYXR1cmUgPSByImluQ29sbGlzaW9uXChccyoiICsgciIsXHMqIi5qb2luKAogICAgICAgIHIiY29uc3QgZG91YmxlXHMqJlxzKiIgKyBhcmcgZm9yIGFyZyBpbiAoIngiLCAieSIsICJ0aGV0YSIpKSArIHIiXCkiCiAgICBmb3IgdGV4dCBpbiAoZGVjbCwgaW1wbCk6CiAgICAgICAgaWYgbGVuKHJlLmZpbmRhbGwoc2lnbmF0dXJlLCB0ZXh0KSkgIT0gMToKICAgICAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiVW5zdXBwb3J0ZWQgaW5Db2xsaXNpb24gc2lnbmF0dXJlIikKICAgIG9sZCA9IHJlLnNlYXJjaChzaWduYXR1cmUsIGRlY2wpLmdyb3VwKCkKICAgIGV4dHJhID0gb2xkWzotMV0gKyAiLCBkb3VibGUgcHJvamVjdGVkX3Z4KSIKICAgIGRlY2wgPSBvbmNlKGRlY2wsIG9sZCArICI7Iiwgb2xkICsgIjtcbiAgYm9vbCAiICsgZXh0cmEgKyAiOyIpCiAgICBvbGQgPSByZS5zZWFyY2goc2lnbmF0dXJlLCBpbXBsKS5ncm91cCgpCiAgICBpbXBsID0gb25jZShpbXBsLCBvbGQsIG9sZCArICJcbntcbiAgcmV0dXJuIGluQ29sbGlzaW9uKHgsIHksIHRoZXRhLCAwLjApO1xufVxuXG4iCiAgICAgICAgICAgICAgICAiYm9vbCBSZWd1bGF0ZWRQdXJlUHVyc3VpdENvbnRyb2xsZXI6OiIgKyBleHRyYSkKICAgICMgUlBQIGNoZWNrcyB0aGUgY3VycmVudCBwb3NlIGJlZm9yZSBwcm9kdWNpbmcgaXRzIGZpcnN0IG1vdG9yIGNvbW1hbmQuCiAgICBjdXJyZW50ID0gcmUuZmluZGFsbCgKICAgICAgICByImluQ29sbGlzaW9uXChccypyb2JvdF9wb3NlXC5wb3NlXC5wb3NpdGlvblwueCxccypyb2JvdF9wb3NlXC5wb3NlXC5wb3NpdGlvblwueSwiCiAgICAgICAgciJccyp0ZjI6OmdldFlhd1wocm9ib3RfcG9zZVwucG9zZVwub3JpZW50YXRpb25cKVxzKlwpIiwgaW1wbCkKICAgIGlmIGxlbihjdXJyZW50KSAhPSAxOgogICAgICAgIHJhaXNlIFZhbHVlRXJyb3IoIlVuc3VwcG9ydGVkIFJQUCBjdXJyZW50IHBvc2UgY2hlY2siKQogICAgaW1wbCA9IG9uY2UoaW1wbCwgY3VycmVudFswXSwgY3VycmVudFswXVs6LTFdICsgIiwgbGluZWFyX3ZlbCkiKQogICAgZnV0dXJlID0gImluQ29sbGlzaW9uKGN1cnJfcG9zZS54LCBjdXJyX3Bvc2UueSwgY3Vycl9wb3NlLnRoZXRhKSIKICAgIGltcGwgPSBvbmNlKGltcGwsIGZ1dHVyZSwgZnV0dXJlWzotMV0gKyAiLCBsaW5lYXJfdmVsKSIpCiAgICBmb290cHJpbnQgPSAiY29zdG1hcF9yb3NfLT5nZXRSb2JvdEZvb3RwcmludCgpIgogICAgaW1wbCA9IG9uY2UoaW1wbCwgIngsIHksIHRoZXRhLCAiICsgZm9vdHByaW50LAogICAgICAgICAgICAgICAgIngsIHksIHRoZXRhLCB3Z2FpOjpwcmVkaWN0aW9uKCIgKyBmb290cHJpbnQgKyAiLCBwcm9qZWN0ZWRfdngpIikKICAgIGltcGwgPSBpbXBsLnJlcGxhY2UoIiNpbmNsdWRlIiwgJyNpbmNsdWRlICJmb3J3YXJkX3RhaWwuaHBwIlxuI2luY2x1ZGUnLCAxKQogICAgcGxhbm5lciA9IHNvdXJjZS5wYXJlbnQgLyBTTUFDCiAgICBpZiBwbGFubmVyID09IHdvcmtzcGFjZSBvciBwbGFubmVyIGluIHdvcmtzcGFjZS5wYXJlbnRzOgogICAgICAgIHJhaXNlIFZhbHVlRXJyb3IoIldvcmtzcGFjZSBtdXN0IGJlIG91dHNpZGUgYm90aCBwYWNrYWdlcyIpCiAgICBpZiBFVC5wYXJzZShzb3VyY2UgLyAicGFja2FnZS54bWwiKS5maW5kdGV4dCgidmVyc2lvbiIpICE9IEVULnBhcnNlKHBsYW5uZXIgLyAicGFja2FnZS54bWwiKS5maW5kdGV4dCgidmVyc2lvbiIpOgogICAgICAgIHJhaXNlIFZhbHVlRXJyb3IoIlNtYWMgYW5kIFJQUCB2ZXJzaW9ucyBkaWZmZXIiKQogICAgc21hY19pbXBsID0gcGF0Y2hfc21hYyhwbGFubmVyKQogICAgbm9kZSwgcGx1Z2luID0gcGF0Y2hfbGF0dGljZShwbGFubmVyKQogICAgZGVzdCA9IHdvcmtzcGFjZSAvICJzcmMiIC8gUEFDS0FHRQogICAgd29ya3NwYWNlLm1rZGlyKHBhcmVudHM9VHJ1ZSkKICAgIHNtYWNfZGVzdCA9IHdvcmtzcGFjZSAvICJzcmMiIC8gU01BQwogICAgc2h1dGlsLmNvcHl0cmVlKHBsYW5uZXIsIHNtYWNfZGVzdCkKICAgIGZvciBuYW1lIGluICgiZm9yd2FyZF90YWlsLmhwcCIsICJnbG9iYWxfZGVwYXJ0dXJlLmhwcCIsICJsYXR0aWNlX3N3ZWVwLmhwcCIpOgogICAgICAgIHNodXRpbC5jb3B5ZmlsZShQYXRoKF9fZmlsZV9fKS53aXRoX25hbWUobmFtZSksIHNtYWNfZGVzdCAvICJzcmMiIC8gbmFtZSkKICAgIChzbWFjX2Rlc3QgLyAic3JjL3NtYWNfcGxhbm5lcl9oeWJyaWQuY3BwIikud3JpdGVfdGV4dChzbWFjX2ltcGwsIGVuY29kaW5nPSJ1dGYtOCIpCiAgICAoc21hY19kZXN0IC8gInNyYy9ub2RlX2xhdHRpY2UuY3BwIikud3JpdGVfdGV4dChub2RlLCBlbmNvZGluZz0idXRmLTgiKQogICAgKHNtYWNfZGVzdCAvICJzcmMvc21hY19wbGFubmVyX2xhdHRpY2UuY3BwIikud3JpdGVfdGV4dChwbHVnaW4sIGVuY29kaW5nPSJ1dGYtOCIpCiAgICBzaHV0aWwuY29weXRyZWUoc291cmNlLCBkZXN0KQogICAgc2h1dGlsLmNvcHlmaWxlKFBhdGgoX19maWxlX18pLndpdGhfbmFtZSgiZm9yd2FyZF90YWlsLmhwcCIpLCBkZXN0IC8gY3BwLnBhcmVudCAvICJmb3J3YXJkX3RhaWwuaHBwIikKICAgIChkZXN0IC8gY3BwKS53cml0ZV90ZXh0KGltcGwsIGVuY29kaW5nPSJ1dGYtOCIpCiAgICAoZGVzdCAvIGhwcCkud3JpdGVfdGV4dChkZWNsLCBlbmNvZGluZz0idXRmLTgiKQoKCmlmIF9fbmFtZV9fID09ICJfX21haW5fXyI6CiAgICBwYXJzZXIgPSBhcmdwYXJzZS5Bcmd1bWVudFBhcnNlcihkZXNjcmlwdGlvbj1fX2RvY19fKQogICAgcGFyc2VyLmFkZF9hcmd1bWVudCgicGFja2FnZSIsIHR5cGU9UGF0aCkKICAgIHBhcnNlci5hZGRfYXJndW1lbnQoIndvcmtzcGFjZSIsIHR5cGU9UGF0aCkKICAgIGFyZ3MgPSBwYXJzZXIucGFyc2VfYXJncygpCiAgICBwcmVwYXJlKGFyZ3MucGFja2FnZS5yZXNvbHZlKCksIGFyZ3Mud29ya3NwYWNlLnJlc29sdmUoKSkK", "808744191cb740b1027d9f9115df7a66d17239c61d2d47ff8b12f04bb383f6db"], "forward_tail.hpp": ["I3ByYWdtYSBvbmNlCiNpbmNsdWRlIDxjbWF0aD4KCm5hbWVzcGFjZSB3Z2FpCnsKLy8gSW5wdXQgaXMgdGhlIGxpdmUgcGFkZGVkIGZvb3RwcmludCwgZXhwcmVzc2VkIGluIGJhc2VfbGluay4KdGVtcGxhdGU8Y2xhc3MgUG9seWdvbj4KUG9seWdvbiBwcmVkaWN0aW9uKFBvbHlnb24gYm9keSwgZG91YmxlIHZ4KQp7CiAgaWYgKCFzdGQ6OmlzZmluaXRlKHZ4KSB8fCB2eCA8PSAwLjAgfHwgYm9keS5zaXplKCkgIT0gNCkgewogICAgcmV0dXJuIGJvZHk7CiAgfQogIGNvbnN0IGRvdWJsZSBwYWQgPSBib2R5WzBdLnggLSAyLjk1OwogIGlmICghc3RkOjppc2Zpbml0ZShwYWQpIHx8IHBhZCA8IDAuMCkgewogICAgcmV0dXJuIGJvZHk7CiAgfQogIGZvciAoaW50IGkgPSAwOyBpIDwgNDsgKytpKSB7CiAgICBjb25zdCBhdXRvICYgcCA9IGJvZHlbaV07CiAgICBjb25zdCBkb3VibGUgeCA9IGkgPCAyID8gMi45NSArIHBhZCA6IC0yLjU1IC0gcGFkOwogICAgY29uc3QgZG91YmxlIHkgPSAoaSA9PSAwIHx8IGkgPT0gMyA/IC0xIDogMSkgKiAoMS4wNSArIHBhZCk7CiAgICBpZiAoIXN0ZDo6aXNmaW5pdGUocC54KSB8fCAhc3RkOjppc2Zpbml0ZShwLnkpIHx8CiAgICAgIHN0ZDo6YWJzKHAueCAtIHgpID4gMWUtNiB8fCBzdGQ6OmFicyhwLnkgLSB5KSA+IDFlLTYpCiAgICB7CiAgICAgIHJldHVybiBib2R5OwogICAgfQogIH0KICBhdXRvIGxlZnQgPSBib2R5WzJdOwogIGF1dG8gcmlnaHQgPSBib2R5WzNdOwogIGxlZnQueCA9IHJpZ2h0LnggPSAtMS4wNSAtIHBhZDsKICAvLyBSZXRhaW4gMTUgY20gYmV5b25kIHRoZSBtZWFzdXJlZCA0MCBjbSBoYWxmIHdpZHRoLCBwbHVzIGNvc3RtYXAgcGFkZGluZy4KICBib2R5WzJdLnkgPSAwLjU1ICsgcGFkOwogIGJvZHlbM10ueSA9IC1ib2R5WzJdLnk7CiAgYm9keS5pbnNlcnQoYm9keS5iZWdpbigpICsgMiwgbGVmdCk7CiAgYm9keS5wdXNoX2JhY2socmlnaHQpOwogIHJldHVybiBib2R5Owp9Cn0gIC8vIG5hbWVzcGFjZSB3Z2FpCg==", "c40b42b1b1b024a2f9434bc70e335f57053fdaf991c3573cdf94e1f738a72ef8"], "global_departure.hpp": ["I3ByYWdtYSBvbmNlCiNpbmNsdWRlICJmb3J3YXJkX3RhaWwuaHBwIgojaW5jbHVkZSA8YWxnb3JpdGhtPgojaW5jbHVkZSA8Y21hdGg+CiNpbmNsdWRlIDx2ZWN0b3I+CgpuYW1lc3BhY2Ugd2dhaQp7Ci8vIE9ubHkgdXNlZCBvbiBhIHJlamVjdGVkIEh5YnJpZC1BKiBzdGFydC4gQWxsIGNvb3JkaW5hdGVzIGFyZSBiYXNlX2xpbmsgaW4gbWFwIG1ldHJlcy4Kc3RydWN0IERlcGFydHVyZQp7CiAgdW5zaWduZWQgaW50IG14ID0gMCwgbXkgPSAwOwogIGRvdWJsZSBzdHJhaWdodCA9IDAsIHggPSAwLCB5ID0gMDsKfTsKCi8vIFNjYW4gdGhlICpmaWxsZWQqIHN3ZXB0IHBvbHlnb24sIGluY2x1ZGluZyBjZWxsIGV4dGVudCwgbm90IGp1c3QgaXRzIHZlcnRpY2VzLgovLyBUaGUgdHdvIG9ibGlxdWUgc2lkZXMgcnVuIGZyb20gdGhlIHBhZGRlZCBzaG91bGRlciB0byB0aGUgcGFkZGVkIHJlYXIgY29ybmVycy4KLy8gQSBjZWxsIGlzIHJlamVjdGVkIHVubGVzcyBhIHNlcGFyYXRpbmcgYXhpcyBwcm92ZXMgaXQgbGllcyBvdXRzaWRlIHRoZSBzd2VlcC4KdGVtcGxhdGU8Y2xhc3MgR3JpZD4KYm9vbCBzd2VlcCgKICBHcmlkICYgZ3JpZCwgZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LCBkb3VibGUgcGFkLCBkb3VibGUgbGVuZ3RoLAogIGJvb2wgdGFwZXJlZCwgZG91YmxlICYgdGFpbF9jbGVhcmFuY2UpCnsKICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogIGNvbnN0IGRvdWJsZSByZXMgPSBncmlkLmdldFJlc29sdXRpb24oKSwgaGFsZiA9IHJlcyAqIDAuNTsKICBjb25zdCBkb3VibGUgcmVhciA9IC0yLjU1IC0gcGFkLCBmcm9udCA9IDIuOTUgKyBwYWQgKyBsZW5ndGgsIHdpZHRoID0gMS4wNSArIHBhZDsKICBjb25zdCBkb3VibGUgbWlkID0gKGZyb250ICsgcmVhcikgKiAwLjUsIHNwYW4gPSAoZnJvbnQgLSByZWFyKSAqIDAuNTsKICBjb25zdCBkb3VibGUgZHggPSBzdGQ6OmFicyhjKSAqIHNwYW4gKyBzdGQ6OmFicyhzKSAqIHdpZHRoOwogIGNvbnN0IGRvdWJsZSBkeSA9IHN0ZDo6YWJzKHMpICogc3BhbiArIHN0ZDo6YWJzKGMpICogd2lkdGg7CiAgdW5zaWduZWQgaW50IHgwLCB5MCwgeDEsIHkxOwogIGlmICghZ3JpZC53b3JsZFRvTWFwKHggKyBtaWQqYyAtIGR4IC0gMWUtOCwgeSArIG1pZCpzIC0gZHkgLSAxZS04LCB4MCwgeTApIHx8CiAgICAhZ3JpZC53b3JsZFRvTWFwKHggKyBtaWQqYyArIGR4ICsgMWUtOCwgeSArIG1pZCpzICsgZHkgKyAxZS04LCB4MSwgeTEpKQogIHsKICAgIHJldHVybiBmYWxzZTsKICB9CiAgY29uc3QgZG91YmxlIGV4dGVudCA9IGhhbGYgKiAoc3RkOjphYnMoYykgKyBzdGQ6OmFicyhzKSkgKyAxZS04OwogIGZvciAodW5zaWduZWQgaW50IGogPSB5MDsgaiA8PSB5MTsgKytqKSB7CiAgICBmb3IgKHVuc2lnbmVkIGludCBpID0geDA7IGkgPD0geDE7ICsraSkgewogICAgICBjb25zdCBhdXRvIGNvc3QgPSBncmlkLmdldENvc3QoaSwgaik7CiAgICAgIGlmIChjb3N0IDwgMjUzKSB7Y29udGludWU7fQogICAgICBkb3VibGUgd3gsIHd5OwogICAgICBncmlkLm1hcFRvV29ybGQoaSwgaiwgd3gsIHd5KTsKICAgICAgY29uc3QgZG91YmxlIHUgPSBjKih3eC14KSArIHMqKHd5LXkpLCB2ID0gLXMqKHd4LXgpICsgYyood3kteSk7CiAgICAgIGlmICh1ICsgZXh0ZW50IDwgcmVhciB8fCB1IC0gZXh0ZW50ID4gZnJvbnQgfHwgc3RkOjphYnModikgLSBleHRlbnQgPiB3aWR0aCkgewogICAgICAgIGNvbnRpbnVlOwogICAgICB9CiAgICAgIC8vIEluc2NyaWJlZCBpbmZsYXRpb24gaXMgYSBjZW50cmUgY29uc3RyYWludCwgbm90IGEgc2Vjb25kIGZvb3RwcmludCBwYWRkaW5nLgogICAgICBpZiAoY29zdCA9PSAyNTMpIHsKICAgICAgICBpZiAoc3RkOjphYnModikgPD0gZXh0ZW50ICYmIHUgPj0gLWV4dGVudCAmJiB1IDw9IGxlbmd0aCArIGV4dGVudCkge3JldHVybiBmYWxzZTt9CiAgICAgICAgY29udGludWU7CiAgICAgIH0KICAgICAgaWYgKCF0YXBlcmVkIHx8IGNvc3QgPT0gMjU1KSB7cmV0dXJuIGZhbHNlO30KICAgICAgLy8gSW4gZm9yd2FyZCB0cmFuc2xhdGlvbiB0aGUgd2lkZXN0IHNlY3Rpb24gYXQgZWFjaCBmaXhlZCB3b3JsZCBwb2ludAogICAgICAvLyBvY2N1cnMgYXQgdGhlIHN0YXJ0LiBCb3RoIHNsb3BpbmcgZWRnZXMgdGhlcmVmb3JlIHN0YXkgYXQgdGhlIHN0YXJ0LgogICAgICBjb25zdCBkb3VibGUgc2xvcGUgPSAodSAtIHJlYXIpIC8gMy4wOwogICAgICBpZiAoc3RkOjphYnModikgLSBleHRlbnQgPD0gMC41NSArIHBhZCArIHNsb3BlICsgZXh0ZW50IC8gMy4wKSB7cmV0dXJuIGZhbHNlO30KICAgICAgdGFpbF9jbGVhcmFuY2UgPSBzdGQ6Om1heCh0YWlsX2NsZWFyYW5jZSwgdSArIGV4dGVudCAtIHJlYXIpOwogICAgfQogIH0KICByZXR1cm4gdHJ1ZTsKfQoKdGVtcGxhdGU8Y2xhc3MgR3JpZCwgY2xhc3MgUG9seWdvbiwgY2xhc3MgQ2hlY2tlcj4KYm9vbCBmaW5kRGVwYXJ0dXJlKAogIEdyaWQgJiBncmlkLCBjb25zdCBQb2x5Z29uICYgYm9keSwgZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LAogIGRvdWJsZSBneCwgZG91YmxlIGd5LCB1bnNpZ25lZCBpbnQgYmluLCBkb3VibGUgYmluX3NpemUsCiAgQ2hlY2tlciAmIGNoZWNrZXIsIERlcGFydHVyZSAmIG91dCkKewogIGNvbnN0IGRvdWJsZSByZXMgPSBncmlkLmdldFJlc29sdXRpb24oKTsKICBpZiAoIXN0ZDo6aXNmaW5pdGUoeWF3KSB8fCAhc3RkOjppc2Zpbml0ZSh4KSB8fCAhc3RkOjppc2Zpbml0ZSh5KSB8fAogICAgIXN0ZDo6aXNmaW5pdGUoZ3gpIHx8ICFzdGQ6OmlzZmluaXRlKGd5KSB8fCAhc3RkOjppc2Zpbml0ZShiaW5fc2l6ZSkgfHwKICAgICEocmVzID49IDAuMDEgJiYgcmVzIDw9IDAuMTApIHx8ICEoYmluX3NpemUgPiAwICYmIGJpbl9zaXplIDw9IDAuMTApIHx8CiAgICBib2R5LnNpemUoKSAhPSA0IHx8IHByZWRpY3Rpb24oYm9keSwgMS4wKS5zaXplKCkgIT0gNikKICB7CiAgICByZXR1cm4gZmFsc2U7CiAgfQogIGNvbnN0IGRvdWJsZSBwYWQgPSBib2R5WzBdLnggLSAyLjk1OwogIGlmIChwYWQgPiAwLjMwKSB7cmV0dXJuIGZhbHNlO30KICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogIGNvbnN0IGRvdWJsZSBhaGVhZCA9IChneC14KSpjICsgKGd5LXkpKnM7CiAgZG91YmxlIGNsZWFyID0gMDsKICAvLyBSZXF1aXJlIGV2aWRlbmNlIG9mIGEgbGV0aGFsIGNlbGwgc29sZWx5IGluIGFuIHVudXNlZCB0YWlsIGNvcm5lci4KICBpZiAoYWhlYWQgPD0gMCB8fCAhc3dlZXAoZ3JpZCwgeCwgeSwgeWF3LCBwYWQsIDAsIHRydWUsIGNsZWFyKSB8fCBjbGVhciA8PSAwKSB7CiAgICByZXR1cm4gZmFsc2U7CiAgfQogIGNvbnN0IGRvdWJsZSB0dXJuID0gc3RkOjphYnMoc3RkOjpyZW1haW5kZXIoYmluKmJpbl9zaXplIC0geWF3LCAyKnN0ZDo6YWNvcygtMS4wKSkpOwogIGlmICh0dXJuID4gYmluX3NpemUgKiAwLjUgKyAxZS01KSB7cmV0dXJuIGZhbHNlO30KICAvLyBJbmNsdWRlIHNuYXBwaW5nIHRvIHRoZSBtYXAgY2VsbCBjZW50cmUgYW5kIHRoZSBoZWFkaW5nIGJpbi4gVGhlIGxhc3QKICAvLyBwb3J0aW9uIGlzIGNoZWNrZWQgd2l0aCBhbiBleHBhbmRlZCBmdWxsIHJlY3RhbmdsZSwgbm90IHRoZSB0YXBlcmVkIGh1bGwuCiAgY29uc3QgZG91YmxlIG1hcmdpbiA9IHJlcypzdGQ6OnNxcnQoMC41KSArIHN0ZDo6aHlwb3QoMi45NStwYWQsIDEuMDUrcGFkKSp0dXJuOwogIGNvbnN0IGRvdWJsZSBqb2luID0gc3RkOjptYXgoMC4zMCwgNipyZXMpOwogIG91dC5zdHJhaWdodCA9IGNsZWFyICsgbWFyZ2luICsgcmVzOwogIGNvbnN0IGRvdWJsZSBkaXN0YW5jZSA9IG91dC5zdHJhaWdodCArIGpvaW47CiAgaWYgKGRpc3RhbmNlID4gMi4yIHx8IGRpc3RhbmNlICsgcmVzID4gYWhlYWQgfHwKICAgICFzd2VlcChncmlkLCB4LCB5LCB5YXcsIHBhZCwgb3V0LnN0cmFpZ2h0LCB0cnVlLCBjbGVhcikgfHwKICAgICFzd2VlcChncmlkLCB4ICsgb3V0LnN0cmFpZ2h0KmMsIHkgKyBvdXQuc3RyYWlnaHQqcywgeWF3LCBwYWQgKyBtYXJnaW4sIGpvaW4sIGZhbHNlLCBjbGVhcikgfHwKICAgICFncmlkLndvcmxkVG9NYXAoeCArIGRpc3RhbmNlKmMsIHkgKyBkaXN0YW5jZSpzLCBvdXQubXgsIG91dC5teSkgfHwKICAgIGNoZWNrZXIuaW5Db2xsaXNpb24oc3RhdGljX2Nhc3Q8ZmxvYXQ+KG91dC5teCksIHN0YXRpY19jYXN0PGZsb2F0PihvdXQubXkpLAogICAgICBzdGF0aWNfY2FzdDxmbG9hdD4oYmluKSwgZmFsc2UpKQogIHsKICAgIHJldHVybiBmYWxzZTsKICB9CiAgZ3JpZC5tYXBUb1dvcmxkKG91dC5teCwgb3V0Lm15LCBvdXQueCwgb3V0LnkpOwogIHJldHVybiB0cnVlOwp9CgovLyBQcmVwZW5kIG9ubHkgdG8gYSBjb21wbGV0ZWQgcGxhbi4gS2VlcCB0aGUgZXhhY3Qgc3RhcnQgYW5kIHRoZSBTbWFjIGpvaW4KLy8gb25jZSBlYWNoLiBObyBzaG9ydGN1dCBvciBzbW9vdGhpbmcgYWNyb3NzIHRoZSB2ZXJpZmllZCBkZXBhcnR1cmUuCnRlbXBsYXRlPGNsYXNzIFBhdGgsIGNsYXNzIFBvc2U+CmJvb2wgcHJlcGVuZERlcGFydHVyZSgKICBQYXRoICYgcGxhbiwgY29uc3QgUG9zZSAmIHN0YXJ0LCBjb25zdCBEZXBhcnR1cmUgJiBkLCBkb3VibGUgeWF3LCBkb3VibGUgcmVzKQp7CiAgaWYgKHBsYW4ucG9zZXMuc2l6ZSgpIDwgMikge3JldHVybiBmYWxzZTt9CiAgY29uc3QgYXV0byAmIHAgPSBwbGFuLnBvc2VzLmZyb250KCkucG9zZS5wb3NpdGlvbjsKICBjb25zdCBhdXRvICYgcSA9IHBsYW4ucG9zZXNbMV0ucG9zZS5wb3NpdGlvbjsKICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogIGlmICghKHN0ZDo6aHlwb3QocC54LWQueCwgcC55LWQueSkgPCAxZS01KSB8fCAhKChxLngtcC54KSpjICsgKHEueS1wLnkpKnMgPiAwKSkgewogICAgcmV0dXJuIGZhbHNlOwogIH0KICBQb3NlIHBvc2UgPSBzdGFydDsKICBwb3NlLmhlYWRlciA9IHBsYW4uaGVhZGVyOwogIGNvbnN0IGRvdWJsZSB4ID0gc3RhcnQucG9zZS5wb3NpdGlvbi54LCB5ID0gc3RhcnQucG9zZS5wb3NpdGlvbi55OwogIGNvbnN0IGRvdWJsZSBheCA9IHggKyBkLnN0cmFpZ2h0KmMsIGF5ID0geSArIGQuc3RyYWlnaHQqczsKICBzdGQ6OnZlY3RvcjxQb3NlPiBwcmVmaXg7CiAgY29uc3QgaW50IG4gPSBzdGF0aWNfY2FzdDxpbnQ+KHN0ZDo6Y2VpbChkLnN0cmFpZ2h0L3JlcykpOwogIGNvbnN0IGludCBrID0gc3RhdGljX2Nhc3Q8aW50PihzdGQ6OmNlaWwoc3RkOjpoeXBvdChkLngtYXgsIGQueS1heSkvcmVzKSk7CiAgZm9yIChpbnQgaSA9IDA7IGkgPCBuK2s7ICsraSkgewogICAgY29uc3QgZG91YmxlIHQgPSBpIDwgbiA/IHN0YXRpY19jYXN0PGRvdWJsZT4oaSkvbiA6IHN0YXRpY19jYXN0PGRvdWJsZT4oaS1uKS9rOwogICAgcG9zZS5wb3NlLnBvc2l0aW9uLnggPSBpIDwgbiA/IHggKyAoYXgteCkqdCA6IGF4ICsgKGQueC1heCkqdDsKICAgIHBvc2UucG9zZS5wb3NpdGlvbi55ID0gaSA8IG4gPyB5ICsgKGF5LXkpKnQgOiBheSArIChkLnktYXkpKnQ7CiAgICBwcmVmaXgucHVzaF9iYWNrKHBvc2UpOwogIH0KICBwbGFuLnBvc2VzLmluc2VydChwbGFuLnBvc2VzLmJlZ2luKCksIHByZWZpeC5iZWdpbigpLCBwcmVmaXguZW5kKCkpOwogIHJldHVybiB0cnVlOwp9Cn0gIC8vIG5hbWVzcGFjZSB3Z2FpCg==", "3bf7ecc417dd163dc340c93cdfa5db9b78e06e812909bcb5795af70679d7f5dd"], "lattice_sweep.hpp": ["I3ByYWdtYSBvbmNlCiNpbmNsdWRlIDxhbGdvcml0aG0+CiNpbmNsdWRlIDxjbWF0aD4KI2luY2x1ZGUgPHN0ZGV4Y2VwdD4KI2luY2x1ZGUgPHZlY3Rvcj4KCm5hbWVzcGFjZSB3Z2FpCnsKLy8gQSBwZXItcGxhbiBpbmRleCBvZiBsZXRoYWwgYW5kIHVua25vd24gY2VsbHMuIENvb3JkaW5hdGVzIHJlZmVyIHRvIGNlbGwKLy8gY2VudHJlcyAoYXMgaW4gU21hYykuIFRoZSBjb3N0bWFwIGlzIGxvY2tlZCBieSBjcmVhdGVQbGFuIGR1cmluZyBjb25zdHJ1Y3Rpb24uCmNsYXNzIExhdHRpY2VTd2VlcAp7CiAgZG91YmxlIHJlc18sIGZyb250XywgcmVhcl8sIGhhbGZfLCBzaGlmdF8sIHR1cm5fLCByZXZlcnNlXzsKICBpbnQgd2lkdGhfLCBoZWlnaHRfOwogIHN0ZDo6dmVjdG9yPHN0ZDo6dmVjdG9yPGludD4+IHJvd3NfOwoKICBib29sIGNsZWFyKGRvdWJsZSB4LCBkb3VibGUgeSwgZG91YmxlIHlhdywgZG91YmxlIGxvdywgZG91YmxlIGhpZ2gsIGRvdWJsZSBleHRyYSkgY29uc3QKICB7CiAgICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogICAgY29uc3QgZG91YmxlIHUgPSAoZnJvbnRfIC0gcmVhcl8pIC8gKDIgKiByZXNfKTsKICAgIGNvbnN0IGRvdWJsZSB2ID0gKGhpZ2ggKyBsb3cpIC8gKDIgKiByZXNfKTsKICAgIHggKz0gYyAqIHUgLSBzICogdjsKICAgIHkgKz0gcyAqIHUgKyBjICogdjsKICAgIGNvbnN0IGRvdWJsZSBhID0gKChmcm9udF8gKyByZWFyXykgKiAuNSArIGV4dHJhKSAvIHJlc187CiAgICBjb25zdCBkb3VibGUgYiA9ICgoaGlnaCAtIGxvdykgKiAuNSArIGV4dHJhKSAvIHJlc187CiAgICAvLyBTQVQgZm9yIGFuIG9yaWVudGVkIHJlY3RhbmdsZSBhbmQgY2xvc2VkIGdyaWQgc3F1YXJlcywgaW5jbHVkaW5nIGNvbnRhY3QuCiAgICBjb25zdCBkb3VibGUgZHggPSBzdGQ6OmFicyhjKSphICsgc3RkOjphYnMocykqYiArIC41MDAwMTsKICAgIGNvbnN0IGRvdWJsZSBkeSA9IHN0ZDo6YWJzKHMpKmEgKyBzdGQ6OmFicyhjKSpiICsgLjUwMDAxOwogICAgaWYgKHgtZHggPD0gLTEgfHwgeS1keSA8PSAtMSB8fCB4K2R4ID49IHdpZHRoXyB8fCB5K2R5ID49IGhlaWdodF8pIHtyZXR1cm4gZmFsc2U7fQogICAgY29uc3QgaW50IGxlZnQgPSBzdGF0aWNfY2FzdDxpbnQ+KHN0ZDo6Y2VpbCh4LWR4KSk7CiAgICBjb25zdCBpbnQgbGFzdCA9IHN0YXRpY19jYXN0PGludD4oc3RkOjpmbG9vcih5K2R5KSk7CiAgICBjb25zdCBkb3VibGUgaCA9IC41KihzdGQ6OmFicyhjKStzdGQ6OmFicyhzKSkgKyAuMDAwMDE7CiAgICBmb3IgKGludCBqID0gc3RhdGljX2Nhc3Q8aW50PihzdGQ6OmNlaWwoeS1keSkpOyBqIDw9IGxhc3Q7ICsraikgewogICAgICBjb25zdCBhdXRvICYgcm93ID0gcm93c19bal07CiAgICAgIGlmIChyb3cuZW1wdHkoKSB8fCByb3cuYmFjaygpPGxlZnQgfHwgcm93LmZyb250KCk+eCtkeCkge2NvbnRpbnVlO30KICAgICAgYXV0byBpdCA9IHN0ZDo6bG93ZXJfYm91bmQocm93LmJlZ2luKCkscm93LmVuZCgpLGxlZnQpOwogICAgICBmb3IgKDsgaXQhPXJvdy5lbmQoKSAmJiAqaXQ8PXgrZHg7ICsraXQpIHsKICAgICAgICBpZiAoc3RkOjphYnMoKCppdC14KSpjKyhqLXkpKnMpPD1hK2ggJiYKICAgICAgICAgIHN0ZDo6YWJzKChqLXkpKmMtKCppdC14KSpzKTw9YitoKSB7cmV0dXJuIGZhbHNlO30KICAgICAgfQogICAgfQogICAgcmV0dXJuIHRydWU7CiAgfQoKcHVibGljOgogIHRlbXBsYXRlPGNsYXNzIE1hcCwgY2xhc3MgUG9seWdvbj4KICBMYXR0aWNlU3dlZXAoY29uc3QgTWFwICYgbWFwLCBjb25zdCBQb2x5Z29uICYgZm9vdHByaW50LCBkb3VibGUgc2hpZnQsIGRvdWJsZSB0dXJuLCBkb3VibGUgcmV2ZXJzZT0yLikKICA6IHJlc18obWFwLmdldFJlc29sdXRpb24oKSksIGZyb250XygwKSwgcmVhcl8oMCksIGhhbGZfKDApLCBzaGlmdF8oc2hpZnQpLCB0dXJuXyh0dXJuKSwKICAgIHJldmVyc2VfKHJldmVyc2UpLCB3aWR0aF8obWFwLmdldFNpemVJbkNlbGxzWCgpKSwgaGVpZ2h0XyhtYXAuZ2V0U2l6ZUluQ2VsbHNZKCkpCiAgewogICAgZm9yIChjb25zdCBhdXRvICYgcCA6IGZvb3RwcmludCkgewogICAgICBmcm9udF89c3RkOjptYXgoZnJvbnRfLGRvdWJsZShwLngpKTsKICAgICAgcmVhcl89c3RkOjptYXgocmVhcl8sLWRvdWJsZShwLngpKTsKICAgICAgaGFsZl89c3RkOjptYXgoaGFsZl8sc3RkOjphYnMoZG91YmxlKHAueSkpKTsKICAgIH0KICAgIGlmICghKHN0ZDo6YWJzKHJlc18tLjA1KTwxZS02ICYmIHdpZHRoXz4wICYmIGhlaWdodF8+MCAmJgogICAgICBmcm9udF8+PTIuOTQ5OTkgJiYgcmVhcl8+PTIuNTQ5OTkgJiYgaGFsZl8+PTEuMDQ5OTkgJiYKICAgICAgc3RkOjppc2Zpbml0ZShmcm9udF8rcmVhcl8raGFsZl8rc2hpZnQrdHVybityZXZlcnNlKSAmJiBzaGlmdD49MCAmJiB0dXJuPj0wICYmIHJldmVyc2U+PTApKQogICAgewogICAgICB0aHJvdyBzdGQ6OnJ1bnRpbWVfZXJyb3IoIk1hbmV1dmVyTGF0dGljZSBpbnZhbGlkIHN3ZWVwIGNvbmZpZ3VyYXRpb24iKTsKICAgIH0KICAgIC8vIFBhZGRlZCBOYXYyIGZvb3RwcmludCBhbHJlYWR5IGNvbnRhaW5zIGdsb2JhbCBwYWRkaW5nLgogICAgdHVybl89c3RkOjptYXgoMC4sdHVybi1zdGQ6Om1pbih7ZnJvbnRfLTIuOTUscmVhcl8tMi41NSxoYWxmXy0xLjA1fSkpOwogICAgcm93c18ucmVzaXplKGhlaWdodF8pOwogICAgY29uc3QgYXV0byAqIGRhdGE9bWFwLmdldENoYXJNYXAoKTsKICAgIGZvciAoaW50IGo9MDsgajxoZWlnaHRfOyArK2opIHsKICAgICAgZm9yIChpbnQgaT0wOyBpPHdpZHRoXzsgKytpKSB7CiAgICAgICAgaWYgKGRhdGFbaip3aWR0aF8raV0+PTI1NCkge3Jvd3NfW2pdLnB1c2hfYmFjayhpKTt9CiAgICAgIH0KICAgIH0KICB9CgogIC8vIFBvc2l0aXZlIHRyYXZlbCByZXNldHMgdGhlIHJldmVyc2UgYnVkZ2V0LiBTaGlmdHMgYW5kIHNwaW5zIGRvIG5vdC4KICBzdGF0aWMgZG91YmxlIHRyYXZlbChkb3VibGUgeWF3LCBkb3VibGUgZHgsIGRvdWJsZSBkeSwgZG91YmxlIGxlbmd0aCkKICB7CiAgICBjb25zdCBkb3VibGUgYWxvbmc9ZHgqc3RkOjpjb3MoeWF3KStkeSpzdGQ6OnNpbih5YXcpOwogICAgcmV0dXJuIHN0ZDo6YWJzKGFsb25nKTwxZS00ID8gMC4gOiBzdGQ6OmNvcHlzaWduKHN0ZDo6bWF4KGxlbmd0aCxzdGQ6Omh5cG90KGR4LGR5KSksYWxvbmcpOwogIH0KICBib29sIGFsbG93c1JldmVyc2UoZG91YmxlIG1ldHJlcykgY29uc3Qge3JldHVybiBtZXRyZXM8PXJldmVyc2VfKzFlLTc7fQoKICBib29sIHZhbGlkKGRvdWJsZSB4LCBkb3VibGUgeSwgZG91YmxlIHlhdywgZG91YmxlIGR4LCBkb3VibGUgZHksIGRvdWJsZSBlbmQpIGNvbnN0CiAgewogICAgaWYgKCFzdGQ6OmlzZmluaXRlKHgreSt5YXcrZHgrZHkrZW5kKSkge3JldHVybiBmYWxzZTt9CiAgICBjb25zdCBkb3VibGUgZGVsdGE9c3RkOjphdGFuMihzdGQ6OnNpbihlbmQteWF3KSxzdGQ6OmNvcyhlbmQteWF3KSk7CiAgICBpZiAoc3RkOjpoeXBvdChkeCxkeSk8MWUtNCkgewogICAgICBjb25zdCBpbnQgbj1zdGQ6Om1heCgxLGludChzdGQ6OmNlaWwoc3RkOjphYnMoZGVsdGEpKjE4MC8zLjE0MTU5MjY1MzU4OTc5MykpKTsKICAgICAgY29uc3QgZG91YmxlIHJhZGl1cz1zdGQ6Omh5cG90KHN0ZDo6bWF4KGZyb250XyxyZWFyXykrdHVybl8saGFsZl8rdHVybl8pOwogICAgICBjb25zdCBkb3VibGUgZXh0cmE9dHVybl8rMipyYWRpdXMqc3RkOjpzaW4oc3RkOjphYnMoZGVsdGEpLyg0Km4pKTsKICAgICAgZm9yIChpbnQgaT0wOyBpPG47ICsraSkgewogICAgICAgIGlmICghY2xlYXIoeCx5LHlhdytkZWx0YSooaSsuNSkvbiwtaGFsZl8saGFsZl8sZXh0cmEpKSB7cmV0dXJuIGZhbHNlO30KICAgICAgfQogICAgfSBlbHNlIGlmIChzdGQ6OmFicyhkZWx0YSk8MWUtNCAmJiBzdGQ6OmFicyhkeCpzdGQ6OmNvcyh5YXcpK2R5KnN0ZDo6c2luKHlhdykpPDFlLTQpIHsKICAgICAgY29uc3QgZG91YmxlIGxhdGVyYWw9ZHkqc3RkOjpjb3MoeWF3KS1keCpzdGQ6OnNpbih5YXcpOwogICAgICBjb25zdCBkb3VibGUgdHJhdmVsPWxhdGVyYWwrc3RkOjpjb3B5c2lnbihzaGlmdF8sbGF0ZXJhbCk7CiAgICAgIHJldHVybiBjbGVhcih4LHkseWF3LC1oYWxmXytzdGQ6Om1pbigwLix0cmF2ZWwpLGhhbGZfK3N0ZDo6bWF4KDAuLHRyYXZlbCksMC4pOwogICAgfQogICAgcmV0dXJuIHRydWU7ICAvLyBPcmlnaW5hbCBTbWFjIGNoZWNrcyBzdGlsbCBhcHBseSB0byBldmVyeSBtb3Rpb24uCiAgfQp9OwoKLy8gT25lIGRlZmluaXRpb24gaW4gbm9kZV9sYXR0aWNlLmNwcCwgc2hhcmVkIGJ5IHRoZSBwbHVnaW4gYW5kIHNlYXJjaCBsaWJyYXJ5Lgpjb25zdCBMYXR0aWNlU3dlZXAgKiAmIGFjdGl2ZVN3ZWVwKCk7CnN0cnVjdCBTd2VlcFNjb3BlCnsKICBjb25zdCBMYXR0aWNlU3dlZXAgKiBwcmV2aW91czsKICBleHBsaWNpdCBTd2VlcFNjb3BlKGNvbnN0IExhdHRpY2VTd2VlcCAqIHApIDogcHJldmlvdXMoYWN0aXZlU3dlZXAoKSkge2FjdGl2ZVN3ZWVwKCk9cDt9CiAgflN3ZWVwU2NvcGUoKSB7YWN0aXZlU3dlZXAoKT1wcmV2aW91czt9Cn07Cn0gIC8vIG5hbWVzcGFjZSB3Z2FpCg==", "27fb85f5878e880a60b846ca5a0f410779f8fd58d88c4258ccc2df103ea10e6f"]}

if __name__ == '__main__':
    for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(sig,interrupted)
    try:
        main(PAYLOAD)
    except Exception as e:
        print('操作未完成',str(e))
        sys.exit(1)
WGAI_PYTHON
