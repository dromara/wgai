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

def offline_source(job, archive, v):
    import tarfile
    require(v=='1.1.20','离线包只适用于 Humble 1.1.20')
    src=job/'navigation2'
    src.mkdir()
    with tarfile.open(archive,'r:xz') as tar:
        for item in tar:
            name=Path(item.name)
            require(item.isfile() and name.parts and name.parts[0] in PACKAGES and '..' not in name.parts,
                    '离线包路径或类型异常')
            dest=src/name
            dest.parent.mkdir(parents=True,exist_ok=True)
            with tar.extractfile(item) as inp, dest.open('xb') as out:
                shutil.copyfileobj(inp,out)
            if item.mode & 0o111: dest.chmod(0o755)
    require(all(version(src/p/'package.xml')==v for p in PACKAGES),'离线源码版本不符')
    print('已使用内嵌 Navigation2 1.1.20 源码',src)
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
    archive=patchdir/'nav2-pair.tar.xz'
    src=offline_source(job,archive,v) if archive.exists() else find_source(job,v)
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

LIO=Path('/home/lio_ws/install/setup.bash')
BEGIN=b'# BEGIN WG-AI NAV2 LIO\n'
END=b'# END WG-AI NAV2 LIO\n'

def lio_setup(old,ws):
    require(old.count(BEGIN)==old.count(END) and old.count(BEGIN)<=1,'已有加载标记不完整')
    if BEGIN in old:
        a=old.index(BEGIN)
        b=old.index(END)+len(END)
        require(b>a and not old[b:].strip(),'已有加载块位置异常')
        old=old[:a]
    setup=ws/'install/local_setup.bash'
    return old.rstrip(b'\n')+b'\n'+BEGIN+('source "'+str(setup)+'" || return 1\n').encode()+END

def verify_lio(ws):
    run('bash','-n',LIO)
    run('bash','--noprofile','--norc','-c','''
source /home/lio_ws/install/setup.bash || exit 1
for pkg in nav2_smac_planner nav2_regulated_pure_pursuit_controller; do
    actual=$(ros2 pkg prefix "$pkg") || exit 1
    echo "$pkg -> $actual"
    [[ "$actual" == "$1/$pkg" ]] || exit 1
done''','verify',ws/'install')

def lio_restore():
    marker=ROOT/'lio-last'
    require(marker.is_file(),'没有手动加载的备份记录')
    job=Path(marker.read_text())
    require(job.parent==ROOT and job.name.startswith('manual-'),'备份目录异常')
    before=(job/'original.bash').read_bytes()
    require(LIO.read_bytes() in (before,(job/'candidate.bash').read_bytes()),'setup.bash 后来被改过，停止覆盖')
    atomic(LIO,before,LIO)
    if (job/'previous-marker').exists():
        atomic(marker,(job/'previous-marker').read_bytes())
    else:
        marker.unlink()
    print('已恢复原 setup.bash，请在新终端启动')

def activate_lio(job,ws,old):
    candidate=lio_setup(old,ws)
    marker=ROOT/'lio-last'
    require(LIO.read_bytes()==old,'编译期间 setup.bash 已变化')
    atomic(job/'original.bash',old)
    atomic(job/'candidate.bash',candidate)
    if marker.exists(): atomic(job/'previous-marker',marker.read_bytes())
    atomic(marker,str(job).encode())
    try:
        atomic(LIO,candidate,LIO)
        verify_lio(ws)
    except BaseException:
        lio_restore()
        raise
    print('已验证 lio_ws 自动加载，原文件备份',job/'original.bash')

FUNCTIONAL = {
    RPP: {'test_regulated_pp':25,'test_path_utils':3},
    SMAC: {'test_a_star':5,'test_collision_checker':5,'test_costmap_downsampler':1,
           'test_lattice_node':6,'test_node2d':2,'test_nodebasic':1,'test_nodehybrid':5,
           'test_smac_2d':2,'test_smac_hybrid':2,'test_smac_lattice':2,'test_smoother':1}
}

def verify_report(report, name, minimum):
    xml=ET.parse(report).getroot()
    cases=list(xml.iter('testcase'))
    require(len(cases)>=minimum and int(xml.get('tests','0'))==len(cases),name+' 用例数量不足')
    require(not any(e.tag in ('error','failure','skipped') for e in xml.iter()) and
            all(c.get('status')=='run' and c.get('result','completed')=='completed' for c in cases),
            name+' 有失败、跳过或未完成的用例')
    if name=='test_regulated_pp':
        require('testDynamicParameter' in {c.get('name') for c in cases},'动态参数用例未执行')
    print('PASS',name,len(cases))

def resume_lio(payload,dirname,old):
    require(re.fullmatch(r'manual-\d{8}-\d{6}-[a-z0-9_]+',dirname),'请指定原构建目录名')
    job=ROOT/dirname
    require(job.is_dir() and not job.is_symlink() and job.stat().st_uid==0 and
            not job.stat().st_mode & 0o077,'原构建目录不是 root 私有目录')
    require(not (job/'original.bash').exists(),'该目录已进行过加载切换，请勿重复续跑')
    ws=job/'wgai_smac_rpp_ws'
    for name,(_,digest) in payload.items():
        require(hashlib.sha256((job/'patch'/name).read_bytes()).hexdigest()==digest,
                '原补丁与本次脚本不一致 '+name)
    for pkg in PACKAGES:
        require(version(ws/'src'/pkg/'package.xml')=='1.1.20','工作空间版本不符')
        tests=ws/'build'/pkg/'test'
        found={p.name for p in tests.glob('test_*') if p.is_file() and os.access(p,os.X_OK)}
        require(found==set(FUNCTIONAL[pkg]),'功能测试清单不匹配 '+str(found))
        require(any((ws/'install'/pkg/'lib').glob('*.so')),'缺少动态库 '+pkg)
    reports=Path(tempfile.mkdtemp(prefix='functional-',dir=job))
    print('仅复测功能，不将格式、版权声明与联网 XML 检查计为通过。报告目录',reports)
    for name in ('test','test_global','test_lattice'):
        run(job/name)
    setup=ws/'install/local_setup.bash'
    for pkg, programs in FUNCTIONAL.items():
        tests=ws/'build'/pkg/'test'
        for name, minimum in programs.items():
            report=reports/(name+'.xml')
            run('bash','--noprofile','--norc','-c',
                'source "$1" || exit 1; shift; exec "$@"','test',setup,
                tests/name,'--gtest_output=xml:'+str(report),cwd=tests,timeout=300)
            verify_report(report,name,minimum)
    run('bash','-n',LIO)
    for pkg in PACKAGES:
        actual=get('bash','-c','source "$1" >&2 && ros2 pkg prefix "$2"','check',setup,pkg)
        require(Path(actual).resolve()==ws/'install'/pkg,'覆盖包路径不符 '+pkg)
    activate_lio(job,ws,old)

def manual(payload, check, lio=False, resume=None):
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
    if lio:
        require(not LIO.is_symlink() and LIO.is_file(),'需要普通文件 '+str(LIO))
        old=LIO.read_bytes()
        lio_setup(old,ROOT/'precheck')
        require('nav2-pair.tar.xz' in payload and v=='1.1.20','需要 1.1.20 离线脚本')
        run('bash','-n',LIO)
    if resume:
        return resume_lio(payload,resume,old)
    require(shutil.disk_usage(ROOT).free>3*1024**3,'剩余空间不足 3 GiB')
    if check:
        print('手动模式预检查通过，未构建或启动 ROS')
        return
    job=Path(tempfile.mkdtemp(prefix=time.strftime('manual-%Y%m%d-%H%M%S-'),dir=ROOT))
    ws=job/'wgai_smac_rpp_ws'
    print('独立构建目录',job)
    build(job,ws,v,payload)
    if lio:
        activate_lio(job,ws,old)
        return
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
    if len(sys.argv)==4 and sys.argv[1:3]==['--lio','--resume-functional']:
        return manual(payload,False,True,sys.argv[3])
    if sys.argv[1:]==['--lio','--rollback']:
        require(LIO.is_file() and not LIO.is_symlink(),'setup.bash 不可用')
        return lio_restore()
    if sys.argv[1:] in (['--lio'],['--lio','--check']):
        return manual(payload,'--check' in sys.argv,True)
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


PAYLOAD={"test_global.cpp": ["I2luY2x1ZGUgImdsb2JhbF9kZXBhcnR1cmUuaHBwIgojaW5jbHVkZSA8Y2Fzc2VydD4KI2luY2x1ZGUgPGlvc3RyZWFtPgoKc3RydWN0IFBvaW50IHtkb3VibGUgeCwgeTt9OwpzdHJ1Y3QgUG9zZSB7aW50IGhlYWRlcjsgc3RydWN0IHtQb2ludCBwb3NpdGlvbjt9IHBvc2U7fTsKc3RydWN0IFBhdGgge2ludCBoZWFkZXI7IHN0ZDo6dmVjdG9yPFBvc2U+IHBvc2VzO307CnN0cnVjdCBDaGVja2VyIHsKICBib29sIGJsb2NrZWQgPSBmYWxzZTsKICBib29sIGluQ29sbGlzaW9uKGNvbnN0IGZsb2F0ICYsIGNvbnN0IGZsb2F0ICYsIGNvbnN0IGZsb2F0ICYsIGNvbnN0IGJvb2wgJiB1bmtub3duKSB7CiAgICBhc3NlcnQoIXVua25vd24pOwogICAgcmV0dXJuIGJsb2NrZWQ7CiAgfQp9OwoKc3RydWN0IEdyaWQgewogIHN0ZDo6dmVjdG9yPHVuc2lnbmVkIGNoYXI+IGNlbGxzID0gc3RkOjp2ZWN0b3I8dW5zaWduZWQgY2hhcj4oNDAwKjQwMCk7CiAgZG91YmxlIGdldFJlc29sdXRpb24oKSBjb25zdCB7cmV0dXJuIDAuMDU7fQogIGJvb2wgd29ybGRUb01hcChkb3VibGUgeCwgZG91YmxlIHksIHVuc2lnbmVkICYgaSwgdW5zaWduZWQgJiBqKSBjb25zdCB7CiAgICBpZiAoeCA8IC0xMCB8fCB5IDwgLTEwIHx8IHggPj0gMTAgfHwgeSA+PSAxMCkge3JldHVybiBmYWxzZTt9CiAgICBpID0gc3RhdGljX2Nhc3Q8dW5zaWduZWQ+KCh4KzEwKSoyMCk7CiAgICBqID0gc3RhdGljX2Nhc3Q8dW5zaWduZWQ+KCh5KzEwKSoyMCk7CiAgICByZXR1cm4gdHJ1ZTsKICB9CiAgdm9pZCBtYXBUb1dvcmxkKHVuc2lnbmVkIGksIHVuc2lnbmVkIGosIGRvdWJsZSAmIHgsIGRvdWJsZSAmIHkpIGNvbnN0IHsKICAgIHggPSAoaSswLjUpKjAuMDUtMTA7CiAgICB5ID0gKGorMC41KSowLjA1LTEwOwogIH0KICB1bnNpZ25lZCBjaGFyIGdldENvc3QodW5zaWduZWQgaSwgdW5zaWduZWQgaikgY29uc3Qge3JldHVybiBjZWxscy5hdChpKzQwMCpqKTt9CiAgdm9pZCBwdXQoZG91YmxlIHgsIGRvdWJsZSB5LCB1bnNpZ25lZCBjaGFyIHZhbHVlID0gMjU0KSB7CiAgICB1bnNpZ25lZCBpLCBqOwogICAgYXNzZXJ0KHdvcmxkVG9NYXAoeCx5LGksaikpOwogICAgY2VsbHMuYXQoaSs0MDAqaikgPSB2YWx1ZTsKICB9Cn07CgppbnQgbWFpbigpIHsKICBjb25zdCBkb3VibGUgc3RlcCA9IHN0ZDo6YWNvcygtMS4wKS8zNjsKICBmb3IgKGRvdWJsZSBwYWQgOiB7MC4sIDAuMTV9KSB7CiAgICBjb25zdCBkb3VibGUgZnJvbnQgPSAyLjk1K3BhZCwgcmVhciA9IC0yLjU1LXBhZCwgdyA9IDEuMDUrcGFkOwogICAgY29uc3Qgc3RkOjp2ZWN0b3I8UG9pbnQ+IGJvZHl7e2Zyb250LC13fSx7ZnJvbnQsd30se3JlYXIsd30se3JlYXIsLXd9fTsKICAgIGZvciAoaW50IGJpbj0wOyBiaW48NzI7ICsrYmluKSB7CiAgICAgIGZvciAoZG91YmxlIHNpZ24gOiB7LTEuLDEufSkgewogICAgICAgIGNvbnN0IGRvdWJsZSB5YXcgPSBzdGQ6OnJlbWFpbmRlcihiaW4qc3RlcCtzaWduKi4wMzcsIDIqc3RkOjphY29zKC0xLjApKTsKICAgICAgICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogICAgICAgIEdyaWQgZ3JpZDsKICAgICAgICBDaGVja2VyIGNoZWNrZXI7CiAgICAgICAgd2dhaTo6RGVwYXJ0dXJlIGQ7CiAgICAgICAgYXV0byBwdXQgPSBbJl0oZG91YmxlIHgsZG91YmxlIHksdW5zaWduZWQgY2hhciBjb3N0KSB7CiAgICAgICAgICBncmlkLnB1dCh4KmMteSpzLHgqcyt5KmMsY29zdCk7CiAgICAgICAgfTsKICAgICAgICBhdXRvIGFsbG93ZWQgPSBbJl0oZG91YmxlIGRpc3RhbmNlKSB7CiAgICAgICAgICByZXR1cm4gd2dhaTo6ZmluZERlcGFydHVyZShncmlkLGJvZHksMCwwLHlhdyxkaXN0YW5jZSpjLGRpc3RhbmNlKnMsYmluLHN0ZXAsY2hlY2tlcixkKTsKICAgICAgICB9OwogICAgICAgIGFzc2VydCghYWxsb3dlZCg2KSk7ICAvLyBubyBldmlkZW5jZSBmb3Igb3ZlcnJpZGluZyBhIHJlamVjdGVkIHN0YXJ0CiAgICAgICAgcHV0KHJlYXIrLjE1LHNpZ24qKHctLjA2KSwyNTQpOwogICAgICAgIGNvbnN0IGF1dG8gb3JpZ2luYWwgPSBncmlkLmNlbGxzOwogICAgICAgIGFzc2VydChhbGxvd2VkKDYpICYmIGQuc3RyYWlnaHQgPiAuMTUgJiYgZC5zdHJhaWdodCA8IDEuKTsKICAgICAgICBhc3NlcnQoZ3JpZC5jZWxscyA9PSBvcmlnaW5hbCk7CiAgICAgICAgUGF0aCBwYXRoezEyLHt7MTIse3tkLngsZC55fX19LHsxMix7e2QueCsuMSpjLGQueSsuMSpzfX19fX07CiAgICAgICAgUG9zZSBzdGFydHs1LHt7MCwwfX19OwogICAgICAgIFBhdGggcmV2ZXJzZSA9IHBhdGg7CiAgICAgICAgcmV2ZXJzZS5wb3Nlcy5iYWNrKCkucG9zZS5wb3NpdGlvbiA9IHtkLngtLjEqYyxkLnktLjEqc307CiAgICAgICAgYXNzZXJ0KCF3Z2FpOjpwcmVwZW5kRGVwYXJ0dXJlKHJldmVyc2Usc3RhcnQsZCx5YXcsLjA1KSk7CiAgICAgICAgUGF0aCBlbXB0eXsxMix7fX07CiAgICAgICAgYXNzZXJ0KCF3Z2FpOjpwcmVwZW5kRGVwYXJ0dXJlKGVtcHR5LHN0YXJ0LGQseWF3LC4wNSkpOwogICAgICAgIGFzc2VydCh3Z2FpOjpwcmVwZW5kRGVwYXJ0dXJlKHBhdGgsc3RhcnQsZCx5YXcsLjA1KSk7CiAgICAgICAgYXNzZXJ0KHBhdGgucG9zZXMuZnJvbnQoKS5wb3NlLnBvc2l0aW9uLnggPT0gMCAmJiBwYXRoLnBvc2VzLmZyb250KCkuaGVhZGVyID09IDEyKTsKICAgICAgICBmb3IgKHNpemVfdCBpPTE7IGkrMTxwYXRoLnBvc2VzLnNpemUoKTsgKytpKSB7CiAgICAgICAgICBjb25zdCBhdXRvICYgYSA9IHBhdGgucG9zZXNbaS0xXS5wb3NlLnBvc2l0aW9uOwogICAgICAgICAgY29uc3QgYXV0byAmIGIgPSBwYXRoLnBvc2VzW2ldLnBvc2UucG9zaXRpb247CiAgICAgICAgICBhc3NlcnQoKGIueC1hLngpKmMrKGIueS1hLnkpKnMgPiAwICYmIHN0ZDo6aHlwb3QoYS54LWIueCxhLnktYi55KSA8IC4wNTAwMDEpOwogICAgICAgIH0KICAgICAgICBhc3NlcnQoIWFsbG93ZWQoLTYpICYmICFhbGxvd2VkKC4xKSk7CiAgICAgICAgY2hlY2tlci5ibG9ja2VkID0gdHJ1ZTsKICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIGNoZWNrZXIuYmxvY2tlZCA9IGZhbHNlOwogICAgICAgIGZvciAoUG9pbnQgb2JzdGFjbGUgOiBzdGQ6OnZlY3RvcjxQb2ludD57e3JlYXIrLjEsMH0se3JlYXIrLjE1LHNpZ24qKC41NStwYWQpfSwKICAgICAgICAgIHswLDB9LHstMSxzaWduKih3LS4wNSl9LHtmcm9udCsuMSwwfSx7ZnJvbnQrLjUsMH19KSB7CiAgICAgICAgICBncmlkLmNlbGxzID0gb3JpZ2luYWw7CiAgICAgICAgICBwdXQob2JzdGFjbGUueCxvYnN0YWNsZS55LDI1NCk7CiAgICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIH0KICAgICAgICBncmlkLmNlbGxzID0gb3JpZ2luYWw7CiAgICAgICAgcHV0KGZyb250Ky4xLDAsMjU1KTsKICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIGdyaWQuY2VsbHMgPSBvcmlnaW5hbDsKICAgICAgICBwdXQoLjE1LDAsMjUzKTsKICAgICAgICBhc3NlcnQoIWFsbG93ZWQoNikpOwogICAgICAgIGdyaWQuY2VsbHMgPSBvcmlnaW5hbDsKICAgICAgICBhdXRvIHdyb25nID0gYm9keTsKICAgICAgICB3cm9uZ1sxXS54ICs9IC4yOwogICAgICAgIGFzc2VydCghd2dhaTo6ZmluZERlcGFydHVyZShncmlkLHdyb25nLDAsMCx5YXcsNipjLDYqcyxiaW4sc3RlcCxjaGVja2VyLGQpKTsKICAgICAgICBhc3NlcnQoIXdnYWk6OmZpbmREZXBhcnR1cmUoZ3JpZCxib2R5LDksOSx5YXcsOSs2KmMsOSs2KnMsYmluLHN0ZXAsY2hlY2tlcixkKSk7CiAgICAgIH0KICAgIH0KICB9CiAgc3RkOjpjb3V0IDw8ICJQQVNTIDI4OCBmb3J3YXJkIGRlcGFydHVyZXMsIHN3ZXB0IG9ic3RhY2xlcywgam9pbiwgcmV2ZXJzZSBhbmQgZmFpbHVyZSBjYXNlc1xuIjsKICByZXR1cm4gMDsKfQo=", "ce3f29436210adfebc1338e634e5982455e693f9c72cd06a1b92093bde78e0c2"], "test.cpp": ["I2luY2x1ZGUgImZvcndhcmRfdGFpbC5ocHAiCiNpbmNsdWRlIDxjYXNzZXJ0PgojaW5jbHVkZSA8dmVjdG9yPgoKc3RydWN0IFBvaW50IHtkb3VibGUgeCwgeTt9Owp1c2luZyBCb2R5ID0gc3RkOjp2ZWN0b3I8UG9pbnQ+OwoKaW50IG1haW4oKQp7CiAgZm9yIChkb3VibGUgcGFkIDogezAuMCwgMC4wMSwgMC4xNX0pIHsKICAgIGNvbnN0IGRvdWJsZSBmcm9udCA9IDIuOTUgKyBwYWQsIGJhY2sgPSAtMi41NSAtIHBhZCwgdyA9IDEuMDUgKyBwYWQ7CiAgICBCb2R5IHJlY3R7e2Zyb250LCAtd30sIHtmcm9udCwgd30sIHtiYWNrLCB3fSwge2JhY2ssIC13fX07CiAgICBmb3IgKGRvdWJsZSB2eCA6IHswLjAsIC0wLjI1LCBzdGQ6Om5hbigiIil9KSB7CiAgICAgIGNvbnN0IGF1dG8gY3VycmVudCA9IHdnYWk6OnByZWRpY3Rpb24ocmVjdCwgdngpOwogICAgICBhc3NlcnQoY3VycmVudC5zaXplKCkgPT0gNCAmJiBjdXJyZW50WzJdLnkgPT0gdyAmJiBjdXJyZW50WzNdLnggPT0gYmFjayk7CiAgICB9CiAgICBjb25zdCBhdXRvIHAgPSB3Z2FpOjpwcmVkaWN0aW9uKHJlY3QsIDAuMDEpOwogICAgYXNzZXJ0KHAuc2l6ZSgpID09IDYgJiYgcFswXS54ID09IGZyb250ICYmIHBbMV0ueSA9PSB3KTsKICAgIGFzc2VydChzdGQ6OmFicyhwWzJdLnggKyB3KSA8IDFlLTYgJiYgcFsyXS55ID09IHcgJiYgcFs1XS55ID09IC13KTsKICAgIGFzc2VydChwWzNdLnggPT0gYmFjayAmJiBwWzRdLnggPT0gYmFjayk7CiAgICBhc3NlcnQoc3RkOjphYnMocFszXS55IC0gMC41NSAtIHBhZCkgPCAxZS02ICYmIHBbNF0ueSA9PSAtcFszXS55KTsKICAgIHJlY3RbM10ueCAtPSAwLjE7CiAgICBhc3NlcnQod2dhaTo6cHJlZGljdGlvbihyZWN0LCAwLjEpLnNpemUoKSA9PSA0KTsKICAgIHJlY3QucG9wX2JhY2soKTsKICAgIGFzc2VydCh3Z2FpOjpwcmVkaWN0aW9uKHJlY3QsIDAuMSkuc2l6ZSgpID09IDMpOwogIH0KfQo=", "d4e771723f3971168b16dfdca0ecadd1af50810f303dc3fa98c75da030106f08"], "test_lattice.cpp": ["I2luY2x1ZGUgImxhdHRpY2Vfc3dlZXAuaHBwIgojaW5jbHVkZSA8Y2Fzc2VydD4KI2luY2x1ZGUgPGlvc3RyZWFtPgpzdHJ1Y3QgUG9pbnQge2RvdWJsZSB4LHk7fTsKc3RydWN0IE1hcCB7CiAgc3RkOjp2ZWN0b3I8dW5zaWduZWQgY2hhcj4gZGF0YT1zdGQ6OnZlY3Rvcjx1bnNpZ25lZCBjaGFyPig0MDAwMCwwKTsKICBpbnQgZ2V0U2l6ZUluQ2VsbHNYKCkgY29uc3Qge3JldHVybiAyMDA7fQogIGludCBnZXRTaXplSW5DZWxsc1koKSBjb25zdCB7cmV0dXJuIDIwMDt9CiAgZG91YmxlIGdldFJlc29sdXRpb24oKSBjb25zdCB7cmV0dXJuIC4wNTt9CiAgY29uc3QgdW5zaWduZWQgY2hhciAqIGdldENoYXJNYXAoKSBjb25zdCB7cmV0dXJuIGRhdGEuZGF0YSgpO30KfTsKaW50IG1haW4oKQp7CiAgTWFwIG1hcDsKICBzdGQ6OnZlY3RvcjxQb2ludD4gZnB7ezMuMTAsLTEuMjB9LHszLjEwLDEuMjB9LHstMi43MCwxLjIwfSx7LTIuNzAsLTEuMjB9fTsKICBjb25zdCBkb3VibGUgZGVnPTMuMTQxNTkyNjUzNTg5NzkzLzE4MDsKICBtYXAuZGF0YVsxNDkqMjAwKzEwMF09MjU0OwogIHdnYWk6OkxhdHRpY2VTd2VlcCB0dXJuKG1hcCxmcCwuMzAsLjUwKTsKICBhc3NlcnQodHVybi5hbGxvd3NSZXZlcnNlKDIuKSAmJiAhdHVybi5hbGxvd3NSZXZlcnNlKDMuMDMpKTsKICB3Z2FpOjpMYXR0aWNlU3dlZXAgZXh0ZW5kZWQobWFwLGZwLC4zMCwuNTAsMTAuKTsKICBhc3NlcnQoZXh0ZW5kZWQuYWxsb3dzUmV2ZXJzZSgzLjAzKSAmJiAhZXh0ZW5kZWQuYWxsb3dzUmV2ZXJzZSgxMC4xKSk7CiAgYXNzZXJ0KGV4dGVuZGVkLnRyYXZlbCgwLDAsLjgsLjgpPT0wICYmIGV4dGVuZGVkLnRyYXZlbCgwLC0uNCwwLC40KTwwKTsKICBhc3NlcnQodHVybi52YWxpZCgxMDAsMTAwLDAsMCwwLDMqZGVnKSk7CiAgYXNzZXJ0KCF0dXJuLnZhbGlkKDEwMCwxMDAsMCwwLDAsOTAqZGVnKSk7CiAgYXNzZXJ0KHR1cm4udmFsaWQoMTAwLDEwMCwxNzkqZGVnLDAsMCwtMTc4KmRlZykpOwogIG1hcC5kYXRhLmFzc2lnbig0MDAwMCwwKTsKICBtYXAuZGF0YVsxMzcqMjAwKzE1Ml09MjU0OwogIHdnYWk6OkxhdHRpY2VTd2VlcCBjb3JuZXIobWFwLGZwLC4zMCwuNTApOwogIGFzc2VydCghY29ybmVyLnZhbGlkKDEwMCwxMDAsMCwwLDAsMTIqZGVnKSk7CiAgYXNzZXJ0KGNvcm5lci52YWxpZCgxMDAsMTAwLDAsMCwwLC0xMipkZWcpKTsKICBtYXAuZGF0YS5hc3NpZ24oNDAwMDAsMCk7CiAgbWFwLmRhdGFbMTMyKjIwMCsxMDBdPTI1NTsKICB3Z2FpOjpMYXR0aWNlU3dlZXAgc2hpZnQobWFwLGZwLC4zMCwuNTApOwogIGFzc2VydCghc2hpZnQudmFsaWQoMTAwLDEwMCwwLDAsLjIsMCkpOwogIGFzc2VydChzaGlmdC52YWxpZCgxMDAsMTAwLDAsMCwtLjIsMCkpOwogIGFzc2VydChzaGlmdC52YWxpZCgxMDAsMTAwLDAsLjQwLDAsMCkpOwogIGFzc2VydCghc2hpZnQudmFsaWQoMTAwLDEsMCwwLC0uMiwwKSk7CiAgbWFwLmRhdGEuYXNzaWduKDQwMDAwLDApOwogIG1hcC5kYXRhWzE0OCoyMDArMTQ4XT0yNTQ7CiAgd2dhaTo6TGF0dGljZVN3ZWVwIGFyYyhtYXAsZnAsLjMwLC41MCk7CiAgYXNzZXJ0KCFhcmMudmFsaWQoMTAwLDEwMCwwLDAsMCw5MCpkZWcpKTsKICBzdGQ6OnZlY3RvcjxQb2ludD4gc3RlcHBlZHt7My4xLC0xLjJ9LHszLjEsMS4yfSx7LTEuMiwxLjJ9LHstMS4yLC41NX0sCiAgICB7LTIuNywuNTV9LHstMi43LC0uNTV9LHstMS4yLC0uNTV9LHstMS4yLC0xLjJ9fTsKICBtYXAuZGF0YS5hc3NpZ24oNDAwMDAsMCk7CiAgbWFwLmRhdGFbMTIwKjIwMCs1Nl09MjU0OwogIHdnYWk6OkxhdHRpY2VTd2VlcCBvbGRCb2R5KG1hcCxmcCwuMzAsLjUwKSwgbmFycm93KG1hcCxzdGVwcGVkLC4zMCwuNTApOwogIGFzc2VydCghb2xkQm9keS52YWxpZCgxMDAsMTAwLDAsMCwtLjIsMCkpOwogIGFzc2VydChuYXJyb3cudmFsaWQoMTAwLDEwMCwwLDAsLS4yLDApKTsKICBhc3NlcnQoIW5hcnJvdy52YWxpZCgxMDAsMTAwLDAsMCwuMiwwKSk7CiAgbWFwLmRhdGFbMTE1KjIwMCs1Nl09MjU1OwogIGFzc2VydCghd2dhaTo6TGF0dGljZVN3ZWVwKG1hcCxzdGVwcGVkLC4zMCwuNTApLnZhbGlkKDEwMCwxMDAsMCwwLDAsMypkZWcpKTsKICBzdGVwcGVkWzNdLnk9Ljg7CiAgYXNzZXJ0KCF3Z2FpOjpMYXR0aWNlU3dlZXAobWFwLHN0ZXBwZWQsLjMwLC41MCkudmFsaWQoMTAwLDEwMCwwLDAsLS4yLDApKTsKICBzdGQ6OmNvdXQ8PCJQQVNTIHNpZ25lZCB0dXJuLCBpbnRlcm1lZGlhdGUgY29sbGlzaW9uLCB3cmFwLCBsYXRlcmFsIG1hcmdpbiwgdW5rbm93biwgYm91bmRhcnlcbiI7Cn0K", "fab966292ff800f13acd62398483d4ab53e89de4695d3523b3a04a5b53c72f1b"], "prepare_overlay.py": ["IiIiQ3JlYXRlIGEgc2VwYXJhdGUgSHVtYmxlIFNtYWMgKyBSUFAgb3ZlcmxheS4gTmV2ZXIgbW9kaWZ5IHRoZSBzdXBwbGllZCBwYWNrYWdlLiIiIgppbXBvcnQgYXJncGFyc2UKZnJvbSBwYXRobGliIGltcG9ydCBQYXRoCmltcG9ydCByZQppbXBvcnQgc2h1dGlsCmltcG9ydCB4bWwuZXRyZWUuRWxlbWVudFRyZWUgYXMgRVQKClNNQUMgPSAibmF2Ml9zbWFjX3BsYW5uZXIiClBBQ0tBR0UgPSAibmF2Ml9yZWd1bGF0ZWRfcHVyZV9wdXJzdWl0X2NvbnRyb2xsZXIiCk5BTUUgPSAicmVndWxhdGVkX3B1cmVfcHVyc3VpdF9jb250cm9sbGVyIgoKCmRlZiBvbmNlKHNvdXJjZSwgb2xkLCBuZXcpOgogICAgaWYgc291cmNlLmNvdW50KG9sZCkgIT0gMToKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJVbnN1cHBvcnRlZCBOYXYyIHNvdXJjZSBvciBhbHJlYWR5IHBhdGNoZWQ6ICIgKyBvbGQpCiAgICByZXR1cm4gc291cmNlLnJlcGxhY2Uob2xkLCBuZXcpCgoKZGVmIHBhdGNoX3NtYWMoc291cmNlKToKICAgIGlmIEVULnBhcnNlKHNvdXJjZSAvICJwYWNrYWdlLnhtbCIpLmZpbmR0ZXh0KCJuYW1lIikgIT0gU01BQzoKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJFeHBlY3RlZCBzaWJsaW5nIHBhY2thZ2UgIiArIFNNQUMpCiAgICBpbXBsID0gKHNvdXJjZSAvICJzcmMvc21hY19wbGFubmVyX2h5YnJpZC5jcHAiKS5yZWFkX3RleHQoZW5jb2Rpbmc9InV0Zi04IikKICAgIGlmICJ3Z2FpOjoiIGluIGltcGwgb3IgaW1wbC5jb3VudCgiX2Ffc3Rhci0+c2V0U3RhcnQoIikgIT0gMToKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJVbmV4cGVjdGVkIG9yIHBhdGNoZWQgU21hYyBzb3VyY2UiKQogICAgaW1wbCA9IGltcGwucmVwbGFjZSgiI2luY2x1ZGUiLCAnI2luY2x1ZGUgImdsb2JhbF9kZXBhcnR1cmUuaHBwIlxuI2luY2x1ZGUnLCAxKQogICAgc3RhcnRfY2FsbCA9ICcgIF9hX3N0YXItPnNldFN0YXJ0KG14X3N0YXJ0LCBteV9zdGFydCwgc3RhcnRfb3JpZW50YXRpb25fYmluX2ludCk7JwogICAgdGFnX2NhbGwgPSAnICBfYV9zdGFyLT5zZXRTdGFydChteCwgbXksIHN0YXRpY19jYXN0PHVuc2lnbmVkIGludD4ob3JpZW50YXRpb25fYmluKSk7JwogICAgdGFnZ2VkID0gdGFnX2NhbGwgaW4gaW1wbAogICAgaWYgdGFnZ2VkOgogICAgICAgIGltcGwgPSBvbmNlKGltcGwsdGFnX2NhbGwsJycnICB1bnNpZ25lZCBpbnQgbXhfc3RhcnQgPSBteCwgbXlfc3RhcnQgPSBteTsKICBjb25zdCBhdXRvIHN0YXJ0X29yaWVudGF0aW9uX2Jpbl9pbnQgPSBzdGF0aWNfY2FzdDx1bnNpZ25lZCBpbnQ+KG9yaWVudGF0aW9uX2Jpbik7CicnJyArIHN0YXJ0X2NhbGwpCiAgICBpbXBsID0gb25jZShpbXBsLCBzdGFydF9jYWxsLCAnJycgIHdnYWk6OkRlcGFydHVyZSBkZXBhcnR1cmU7CiAgY29uc3QgZG91YmxlIGluaXRpYWxfeWF3ID0gdGYyOjpnZXRZYXcoc3RhcnQucG9zZS5vcmllbnRhdGlvbik7CiAgY29uc3QgYm9vbCB0YWlsX3N0YXJ0ID0gX2NvbGxpc2lvbl9jaGVja2VyLmluQ29sbGlzaW9uKAogICAgc3RhdGljX2Nhc3Q8ZmxvYXQ+KG14X3N0YXJ0KSwgc3RhdGljX2Nhc3Q8ZmxvYXQ+KG15X3N0YXJ0KSwKICAgIHN0YXRpY19jYXN0PGZsb2F0PihzdGFydF9vcmllbnRhdGlvbl9iaW5faW50KSwgX2FsbG93X3Vua25vd24pOwogIGlmICh0YWlsX3N0YXJ0KSB7CiAgICBpZiAoX2Nvc3RtYXBfZG93bnNhbXBsZXIgfHwgX2Nvc3RtYXBfcm9zLT5nZXRVc2VSYWRpdXMoKSB8fAogICAgICAhd2dhaTo6ZmluZERlcGFydHVyZSgKICAgICAgICAqY29zdG1hcCwgX2Nvc3RtYXBfcm9zLT5nZXRSb2JvdEZvb3RwcmludCgpLAogICAgICAgIHN0YXJ0LnBvc2UucG9zaXRpb24ueCwgc3RhcnQucG9zZS5wb3NpdGlvbi55LCBpbml0aWFsX3lhdywKICAgICAgICBnb2FsLnBvc2UucG9zaXRpb24ueCwgZ29hbC5wb3NlLnBvc2l0aW9uLnksCiAgICAgICAgc3RhcnRfb3JpZW50YXRpb25fYmluX2ludCwgX2FuZ2xlX2Jpbl9zaXplLCBfY29sbGlzaW9uX2NoZWNrZXIsIGRlcGFydHVyZSkpCiAgICB7CiAgICAgIFJDTENQUF9XQVJOKF9sb2dnZXIsICJTdGFydGluZyBwb2ludCBpbiBsZXRoYWwgc3BhY2U6IG5vIHZlcmlmaWVkIGZvcndhcmQgZGVwYXJ0dXJlIik7CiAgICAgIHJldHVybiBuYXZfbXNnczo6bXNnOjpQYXRoe307CiAgICB9CiAgICBteF9zdGFydCA9IGRlcGFydHVyZS5teDsKICAgIG15X3N0YXJ0ID0gZGVwYXJ0dXJlLm15OwogIH0KICBfYV9zdGFyLT5zZXRTdGFydChteF9zdGFydCwgbXlfc3RhcnQsIHN0YXJ0X29yaWVudGF0aW9uX2Jpbl9pbnQpOycnJykKICAgIGlmIG5vdCB0YWdnZWQ6CiAgICAgICAgaW1wbCA9IG9uY2UoaW1wbCwgJyAgICBwb3NlLnBvc2UgPSBzdGFydC5wb3NlOycsICcnJyAgICBpZiAodGFpbF9zdGFydCkge3JldHVybiBwbGFuO30KICAgIHBvc2UucG9zZSA9IHN0YXJ0LnBvc2U7JycnKQogICAgYW5jaG9yID0gJyAgLy8gUHVibGlzaCByYXcgcGF0aCBmb3IgZGVidWdcbiAgaWYgKF9yYXdfcGxhbl9wdWJsaXNoZXInCiAgICBpbXBsID0gb25jZShpbXBsLCBhbmNob3IsICcnJyAgaWYgKHRhaWxfc3RhcnQpIHsKICAgIGlmICghd2dhaTo6cHJlcGVuZERlcGFydHVyZShwbGFuLCBzdGFydCwgZGVwYXJ0dXJlLCBpbml0aWFsX3lhdywgY29zdG1hcC0+Z2V0UmVzb2x1dGlvbigpKSkgewogICAgICBSQ0xDUFBfV0FSTihfbG9nZ2VyLCAiUmVqZWN0ZWQgZGlzY29ubmVjdGVkIG9yIHJldmVyc2luZyBkZXBhcnR1cmUiKTsKICAgICAgcGxhbi5wb3Nlcy5jbGVhcigpOwogICAgICByZXR1cm4gcGxhbjsKICAgIH0KICAgIFJDTENQUF9JTkZPKF9sb2dnZXIsICJWZXJpZmllZCBmb3J3YXJkIHRhaWwgZGVwYXJ0dXJlIHRvICglLjNmLCAlLjNmKSIsCiAgICAgIGRlcGFydHVyZS54LCBkZXBhcnR1cmUueSk7CiAgfQoKJycnICsgYW5jaG9yKQogICAgcmV0dXJuIG9uY2UoaW1wbCwgJ2lmIChfc21vb3RoZXIgJiYgbnVtX2l0ZXJhdGlvbnMgPiAxKScsCiAgICAgICAgICAgICAgICAnaWYgKCF0YWlsX3N0YXJ0ICYmIF9zbW9vdGhlciAmJiBudW1faXRlcmF0aW9ucyA+IDEpJykKCgpkZWYgcGF0Y2hfbGF0dGljZShzb3VyY2UpOgogICAgbm9kZSA9IChzb3VyY2UgLyAic3JjL25vZGVfbGF0dGljZS5jcHAiKS5yZWFkX3RleHQoZW5jb2Rpbmc9InV0Zi04IikKICAgIHBsdWdpbiA9IChzb3VyY2UgLyAic3JjL3NtYWNfcGxhbm5lcl9sYXR0aWNlLmNwcCIpLnJlYWRfdGV4dChlbmNvZGluZz0idXRmLTgiKQogICAgaWYgJ2xhdHRpY2Vfc3dlZXAuaHBwJyBpbiBub2RlICsgcGx1Z2luOgogICAgICAgIHJhaXNlIFZhbHVlRXJyb3IoIlNtYWMgbGF0dGljZSBhbHJlYWR5IHBhdGNoZWQiKQogICAgbm9kZSA9IG9uY2Uobm9kZSwgIm5hbWVzcGFjZSBuYXYyX3NtYWNfcGxhbm5lclxueyIsICcnJyNpbmNsdWRlICJsYXR0aWNlX3N3ZWVwLmhwcCIKY29uc3Qgd2dhaTo6TGF0dGljZVN3ZWVwICogJiB3Z2FpOjphY3RpdmVTd2VlcCgpCnsKICBzdGF0aWMgdGhyZWFkX2xvY2FsIGNvbnN0IHdnYWk6OkxhdHRpY2VTd2VlcCAqIGN1cnJlbnQgPSBudWxscHRyOwogIHJldHVybiBjdXJyZW50Owp9CgpuYW1lc3BhY2UgbmF2Ml9zbWFjX3BsYW5uZXIKeycnJykKICAgICMgUHJvamVjdGVkIGhlYWRpbmcgaXMgYWxyZWFkeSBjb3JyZWN0ZWQgZm9yIHJldmVyc2UgcHJpbWl0aXZlcy4KICAgIGFuY2hvciA9ICIgICAgaW5kZXggPSBOb2RlTGF0dGljZTo6Z2V0SW5kZXgoIgogICAgbG9vcCA9ICIgICAgY29uc3QgTW90aW9uUG9zZSAmIGVuZF9wb3NlID0gbW90aW9uX3ByaW1pdGl2ZXNbaV0tPnBvc2VzLmJhY2soKTsiCiAgICBub2RlID0gb25jZShub2RlLCBsb29wLCAnJycgICAgY29uc3QgYXV0byAqIHN3ZWVwID0gd2dhaTo6YWN0aXZlU3dlZXAoKTsKJycnICsgbG9vcCkKICAgIG5vZGUgPSBvbmNlKG5vZGUsIGFuY2hvciwgJycnICAgIGlmIChzd2VlcCkgewogICAgICBjb25zdCBkb3VibGUgdHJhdmVsID0gd2dhaTo6TGF0dGljZVN3ZWVwOjp0cmF2ZWwoCiAgICAgICAgbW90aW9uX3RhYmxlLmdldEFuZ2xlRnJvbUJpbih0aGlzLT5wb3NlLnRoZXRhKSwgZW5kX3Bvc2UuX3gsIGVuZF9wb3NlLl95LAogICAgICAgIG1vdGlvbl9wcmltaXRpdmVzW2ldLT50cmFqZWN0b3J5X2xlbmd0aCk7CiAgICAgIGlmICh0cmF2ZWwgPCAwLikgewogICAgICAgIGRvdWJsZSByZXZlcnNlID0gLXRyYXZlbDsKICAgICAgICAvLyBBIHNpZGV3YXlzIG1vdGlvbiBvciBhIHNwaW4gZG9lcyBub3QgcmVzZXQgdGhlIFBMQyBvZG9tZXRyeSBsaW1pdC4KICAgICAgICBOb2RlUHRyIGN1cnNvciA9IHRoaXM7CiAgICAgICAgd2hpbGUgKGN1cnNvci0+cGFyZW50ICYmIHN3ZWVwLT5hbGxvd3NSZXZlcnNlKHJldmVyc2UpKSB7CiAgICAgICAgICBhdXRvICogcHJpb3IgPSBjdXJzb3ItPmdldE1vdGlvblByaW1pdGl2ZSgpOwogICAgICAgICAgaWYgKCFwcmlvcikge2JyZWFrO30KICAgICAgICAgIGNvbnN0IGF1dG8gJiBsYXN0ID0gcHJpb3ItPnBvc2VzLmJhY2soKTsKICAgICAgICAgIGNvbnN0IGRvdWJsZSBkaXN0YW5jZSA9IHdnYWk6OkxhdHRpY2VTd2VlcDo6dHJhdmVsKAogICAgICAgICAgICBtb3Rpb25fdGFibGUuZ2V0QW5nbGVGcm9tQmluKGN1cnNvci0+cGFyZW50LT5wb3NlLnRoZXRhKSwKICAgICAgICAgICAgbGFzdC5feCwgbGFzdC5feSwgcHJpb3ItPnRyYWplY3RvcnlfbGVuZ3RoKTsKICAgICAgICAgIGlmIChkaXN0YW5jZSA+IDAuKSB7YnJlYWs7fQogICAgICAgICAgcmV2ZXJzZSAtPSBkaXN0YW5jZTsKICAgICAgICAgIGN1cnNvciA9IGN1cnNvci0+cGFyZW50OwogICAgICAgIH0KICAgICAgICBpZiAoIXN3ZWVwLT5hbGxvd3NSZXZlcnNlKHJldmVyc2UpKSB7Y29udGludWU7fQogICAgICB9CiAgICB9CiAgICBpZiAoc3dlZXAgJiYgIXN3ZWVwLT52YWxpZCgKICAgICAgICB0aGlzLT5wb3NlLngsIHRoaXMtPnBvc2UueSwgbW90aW9uX3RhYmxlLmdldEFuZ2xlRnJvbUJpbih0aGlzLT5wb3NlLnRoZXRhKSwKICAgICAgICBlbmRfcG9zZS5feCwgZW5kX3Bvc2UuX3ksIG1vdGlvbl90YWJsZS5nZXRBbmdsZUZyb21CaW4obW90aW9uX3Byb2plY3Rpb24udGhldGEpKSkKICAgIHsKICAgICAgY29udGludWU7CiAgICB9CgonJycgKyBhbmNob3IpCiAgICBwbHVnaW4gPSBwbHVnaW4ucmVwbGFjZSgiI2luY2x1ZGUiLCAnI2luY2x1ZGUgImxhdHRpY2Vfc3dlZXAuaHBwIlxuI2luY2x1ZGUgPG1lbW9yeT5cbiNpbmNsdWRlJywgMSkKICAgIHBsdWdpbiA9IG9uY2UocGx1Z2luLCAiICBfbmFtZSA9IG5hbWU7IiwgJycnICBfbmFtZSA9IG5hbWU7CiAgaWYgKG5hbWUgPT0gIk1hbmV1dmVyTGF0dGljZSIpIHsKICAgIG5hdjJfdXRpbDo6ZGVjbGFyZV9wYXJhbWV0ZXJfaWZfbm90X2RlY2xhcmVkKAogICAgICBub2RlLCBuYW1lICsgIi5zaGlmdF9tYXJnaW5fbSIsIHJjbGNwcDo6UGFyYW1ldGVyVmFsdWUoMC4zMCkpOwogICAgbmF2Ml91dGlsOjpkZWNsYXJlX3BhcmFtZXRlcl9pZl9ub3RfZGVjbGFyZWQoCiAgICAgIG5vZGUsIG5hbWUgKyAiLnR1cm5fbWFyZ2luX20iLCByY2xjcHA6OlBhcmFtZXRlclZhbHVlKDAuNTApKTsKICAgIG5hdjJfdXRpbDo6ZGVjbGFyZV9wYXJhbWV0ZXJfaWZfbm90X2RlY2xhcmVkKAogICAgICBub2RlLCBuYW1lICsgIi5yZXZlcnNlX2xpbWl0X20iLCByY2xjcHA6OlBhcmFtZXRlclZhbHVlKDIuMCkpOwogICAgUkNMQ1BQX0lORk8oX2xvZ2dlciwgIk1hbmV1dmVyTGF0dGljZSBzaWduZWQgc3dlZXAgdjIgZW5hYmxlZCIpOwogIH0nJycpCiAgICAjIFJlYWQgdGhlIHBhcmFtZXRlciBzbmFwc2hvdCBiZWZvcmUgdGFraW5nIHBsYW5uZXIgbG9ja3MsIHNpbmNlIGEgUk9TCiAgICAjIHBhcmFtZXRlciBjYWxsYmFjayB0YWtlcyB0aGVtIGluIHBhcmFtZXRlciAtPiBwbGFubmVyIG9yZGVyLgogICAgYW5jaG9yID0gIiAgc3RkOjpsb2NrX2d1YXJkPHN0ZDo6bXV0ZXg+IGxvY2tfcmVpbml0KF9tdXRleCk7XG4gIHN0ZWFkeV9jbG9jazo6dGltZV9wb2ludCBhID0gc3RlYWR5X2Nsb2NrOjpub3coKTsiCiAgICBwbHVnaW4gPSBvbmNlKHBsdWdpbiwgYW5jaG9yLCAnJycgIHN0ZDo6dmVjdG9yPHJjbGNwcDo6UGFyYW1ldGVyPiBsaW1pdHM7CiAgaWYgKF9uYW1lID09ICJNYW5ldXZlckxhdHRpY2UiKSB7CiAgICBhdXRvIG93bmVyID0gX25vZGUubG9jaygpOwogICAgaWYgKCFvd25lcikge3Rocm93IHN0ZDo6cnVudGltZV9lcnJvcigiUGxhbm5lciBub2RlIHVuYXZhaWxhYmxlIik7fQogICAgbGltaXRzID0gb3duZXItPmdldF9wYXJhbWV0ZXJzKHsKICAgICAgX25hbWUgKyAiLnNoaWZ0X21hcmdpbl9tIiwgX25hbWUgKyAiLnR1cm5fbWFyZ2luX20iLCBfbmFtZSArICIucmV2ZXJzZV9saW1pdF9tIn0pOwogICAgaWYgKGxpbWl0cy5zaXplKCkgIT0gMykge3Rocm93IHN0ZDo6cnVudGltZV9lcnJvcigiTWlzc2luZyBzd2VlcCBwYXJhbWV0ZXJzIik7fQogIH0KJycnICsgYW5jaG9yKQogICAgYW5jaG9yID0gIiAgc3RkOjp1bmlxdWVfbG9jazxuYXYyX2Nvc3RtYXBfMmQ6OkNvc3RtYXAyRDo6bXV0ZXhfdD4gbG9jaygqKF9jb3N0bWFwLT5nZXRNdXRleCgpKSk7IgogICAgcGx1Z2luID0gb25jZShwbHVnaW4sIGFuY2hvciwgYW5jaG9yICsgJycnCiAgc3RkOjp1bmlxdWVfcHRyPHdnYWk6OkxhdHRpY2VTd2VlcD4gc3dlZXA7CiAgaWYgKCFsaW1pdHMuZW1wdHkoKSkgewogICAgc3dlZXAgPSBzdGQ6Om1ha2VfdW5pcXVlPHdnYWk6OkxhdHRpY2VTd2VlcD4oCiAgICAgICpfY29zdG1hcCwgX2Nvc3RtYXBfcm9zLT5nZXRSb2JvdEZvb3RwcmludCgpLAogICAgICBsaW1pdHNbMF0uYXNfZG91YmxlKCksIGxpbWl0c1sxXS5hc19kb3VibGUoKSwgbGltaXRzWzJdLmFzX2RvdWJsZSgpKTsKICB9CiAgd2dhaTo6U3dlZXBTY29wZSBzd2VlcF9zY29wZShzd2VlcC5nZXQoKSk7JycnKQogICAgcmV0dXJuIG5vZGUsIHBsdWdpbgoKCmRlZiBwcmVwYXJlKHNvdXJjZSwgd29ya3NwYWNlKToKICAgIGlmIEVULnBhcnNlKHNvdXJjZSAvICJwYWNrYWdlLnhtbCIpLmZpbmR0ZXh0KCJuYW1lIikgIT0gUEFDS0FHRToKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJFeHBlY3RlZCAiICsgUEFDS0FHRSkKICAgIGlmIHNvdXJjZSA9PSB3b3Jrc3BhY2Ugb3Igc291cmNlIGluIHdvcmtzcGFjZS5wYXJlbnRzIG9yIHdvcmtzcGFjZS5leGlzdHMoKToKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJDaG9vc2UgYSBuZXcgd29ya3NwYWNlIG91dHNpZGUgdGhlIG9yaWdpbmFsIHBhY2thZ2UiKQogICAgY3BwID0gUGF0aCgic3JjIiwgTkFNRSArICIuY3BwIikKICAgIGhwcCA9IFBhdGgoImluY2x1ZGUiLCBQQUNLQUdFLCBOQU1FICsgIi5ocHAiKQogICAgaW1wbCA9IChzb3VyY2UgLyBjcHApLnJlYWRfdGV4dChlbmNvZGluZz0idXRmLTgiKQogICAgZGVjbCA9IChzb3VyY2UgLyBocHApLnJlYWRfdGV4dChlbmNvZGluZz0idXRmLTgiKQogICAgaWYgIndnYWk6OnByZWRpY3Rpb24iIGluIGltcGwgb3IgaW1wbC5jb3VudCgiaW5Db2xsaXNpb24oIikgIT0gMzoKICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJVbmV4cGVjdGVkIGNvbGxpc2lvbiBjaGVjayBsYXlvdXQiKQogICAgIyBFeHRlcm5hbCBjYWxsZXJzIHdpdGhvdXQgYSBzaWduZWQgdmVsb2NpdHkgcmV0YWluIHRoZSBmdWxsIGZvb3RwcmludC4KICAgIHNpZ25hdHVyZSA9IHIiaW5Db2xsaXNpb25cKFxzKiIgKyByIixccyoiLmpvaW4oCiAgICAgICAgciJjb25zdCBkb3VibGVccyomXHMqIiArIGFyZyBmb3IgYXJnIGluICgieCIsICJ5IiwgInRoZXRhIikpICsgciJcKSIKICAgIGZvciB0ZXh0IGluIChkZWNsLCBpbXBsKToKICAgICAgICBpZiBsZW4ocmUuZmluZGFsbChzaWduYXR1cmUsIHRleHQpKSAhPSAxOgogICAgICAgICAgICByYWlzZSBWYWx1ZUVycm9yKCJVbnN1cHBvcnRlZCBpbkNvbGxpc2lvbiBzaWduYXR1cmUiKQogICAgb2xkID0gcmUuc2VhcmNoKHNpZ25hdHVyZSwgZGVjbCkuZ3JvdXAoKQogICAgZXh0cmEgPSBvbGRbOi0xXSArICIsIGRvdWJsZSBwcm9qZWN0ZWRfdngpIgogICAgZGVjbCA9IG9uY2UoZGVjbCwgb2xkICsgIjsiLCBvbGQgKyAiO1xuICBib29sICIgKyBleHRyYSArICI7IikKICAgIG9sZCA9IHJlLnNlYXJjaChzaWduYXR1cmUsIGltcGwpLmdyb3VwKCkKICAgIGltcGwgPSBvbmNlKGltcGwsIG9sZCwgb2xkICsgIlxue1xuICByZXR1cm4gaW5Db2xsaXNpb24oeCwgeSwgdGhldGEsIDAuMCk7XG59XG5cbiIKICAgICAgICAgICAgICAgICJib29sIFJlZ3VsYXRlZFB1cmVQdXJzdWl0Q29udHJvbGxlcjo6IiArIGV4dHJhKQogICAgIyBSUFAgY2hlY2tzIHRoZSBjdXJyZW50IHBvc2UgYmVmb3JlIHByb2R1Y2luZyBpdHMgZmlyc3QgbW90b3IgY29tbWFuZC4KICAgIGN1cnJlbnQgPSByZS5maW5kYWxsKAogICAgICAgIHIiaW5Db2xsaXNpb25cKFxzKnJvYm90X3Bvc2VcLnBvc2VcLnBvc2l0aW9uXC54LFxzKnJvYm90X3Bvc2VcLnBvc2VcLnBvc2l0aW9uXC55LCIKICAgICAgICByIlxzKnRmMjo6Z2V0WWF3XChyb2JvdF9wb3NlXC5wb3NlXC5vcmllbnRhdGlvblwpXHMqXCkiLCBpbXBsKQogICAgaWYgbGVuKGN1cnJlbnQpICE9IDE6CiAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiVW5zdXBwb3J0ZWQgUlBQIGN1cnJlbnQgcG9zZSBjaGVjayIpCiAgICBpbXBsID0gb25jZShpbXBsLCBjdXJyZW50WzBdLCBjdXJyZW50WzBdWzotMV0gKyAiLCBsaW5lYXJfdmVsKSIpCiAgICBmdXR1cmUgPSAiaW5Db2xsaXNpb24oY3Vycl9wb3NlLngsIGN1cnJfcG9zZS55LCBjdXJyX3Bvc2UudGhldGEpIgogICAgaW1wbCA9IG9uY2UoaW1wbCwgZnV0dXJlLCBmdXR1cmVbOi0xXSArICIsIGxpbmVhcl92ZWwpIikKICAgIGZvb3RwcmludCA9ICJjb3N0bWFwX3Jvc18tPmdldFJvYm90Rm9vdHByaW50KCkiCiAgICBpbXBsID0gb25jZShpbXBsLCAieCwgeSwgdGhldGEsICIgKyBmb290cHJpbnQsCiAgICAgICAgICAgICAgICAieCwgeSwgdGhldGEsIHdnYWk6OnByZWRpY3Rpb24oIiArIGZvb3RwcmludCArICIsIHByb2plY3RlZF92eCkiKQogICAgaW1wbCA9IGltcGwucmVwbGFjZSgiI2luY2x1ZGUiLCAnI2luY2x1ZGUgImZvcndhcmRfdGFpbC5ocHAiXG4jaW5jbHVkZScsIDEpCiAgICBwbGFubmVyID0gc291cmNlLnBhcmVudCAvIFNNQUMKICAgIGlmIHBsYW5uZXIgPT0gd29ya3NwYWNlIG9yIHBsYW5uZXIgaW4gd29ya3NwYWNlLnBhcmVudHM6CiAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiV29ya3NwYWNlIG11c3QgYmUgb3V0c2lkZSBib3RoIHBhY2thZ2VzIikKICAgIGlmIEVULnBhcnNlKHNvdXJjZSAvICJwYWNrYWdlLnhtbCIpLmZpbmR0ZXh0KCJ2ZXJzaW9uIikgIT0gRVQucGFyc2UocGxhbm5lciAvICJwYWNrYWdlLnhtbCIpLmZpbmR0ZXh0KCJ2ZXJzaW9uIik6CiAgICAgICAgcmFpc2UgVmFsdWVFcnJvcigiU21hYyBhbmQgUlBQIHZlcnNpb25zIGRpZmZlciIpCiAgICBzbWFjX2ltcGwgPSBwYXRjaF9zbWFjKHBsYW5uZXIpCiAgICBub2RlLCBwbHVnaW4gPSBwYXRjaF9sYXR0aWNlKHBsYW5uZXIpCiAgICBkZXN0ID0gd29ya3NwYWNlIC8gInNyYyIgLyBQQUNLQUdFCiAgICB3b3Jrc3BhY2UubWtkaXIocGFyZW50cz1UcnVlKQogICAgc21hY19kZXN0ID0gd29ya3NwYWNlIC8gInNyYyIgLyBTTUFDCiAgICBzaHV0aWwuY29weXRyZWUocGxhbm5lciwgc21hY19kZXN0KQogICAgZm9yIG5hbWUgaW4gKCJmb3J3YXJkX3RhaWwuaHBwIiwgImdsb2JhbF9kZXBhcnR1cmUuaHBwIiwgImxhdHRpY2Vfc3dlZXAuaHBwIik6CiAgICAgICAgc2h1dGlsLmNvcHlmaWxlKFBhdGgoX19maWxlX18pLndpdGhfbmFtZShuYW1lKSwgc21hY19kZXN0IC8gInNyYyIgLyBuYW1lKQogICAgKHNtYWNfZGVzdCAvICJzcmMvc21hY19wbGFubmVyX2h5YnJpZC5jcHAiKS53cml0ZV90ZXh0KHNtYWNfaW1wbCwgZW5jb2Rpbmc9InV0Zi04IikKICAgIChzbWFjX2Rlc3QgLyAic3JjL25vZGVfbGF0dGljZS5jcHAiKS53cml0ZV90ZXh0KG5vZGUsIGVuY29kaW5nPSJ1dGYtOCIpCiAgICAoc21hY19kZXN0IC8gInNyYy9zbWFjX3BsYW5uZXJfbGF0dGljZS5jcHAiKS53cml0ZV90ZXh0KHBsdWdpbiwgZW5jb2Rpbmc9InV0Zi04IikKICAgIHNodXRpbC5jb3B5dHJlZShzb3VyY2UsIGRlc3QpCiAgICBzaHV0aWwuY29weWZpbGUoUGF0aChfX2ZpbGVfXykud2l0aF9uYW1lKCJmb3J3YXJkX3RhaWwuaHBwIiksIGRlc3QgLyBjcHAucGFyZW50IC8gImZvcndhcmRfdGFpbC5ocHAiKQogICAgKGRlc3QgLyBjcHApLndyaXRlX3RleHQoaW1wbCwgZW5jb2Rpbmc9InV0Zi04IikKICAgIChkZXN0IC8gaHBwKS53cml0ZV90ZXh0KGRlY2wsIGVuY29kaW5nPSJ1dGYtOCIpCgoKaWYgX19uYW1lX18gPT0gIl9fbWFpbl9fIjoKICAgIHBhcnNlciA9IGFyZ3BhcnNlLkFyZ3VtZW50UGFyc2VyKGRlc2NyaXB0aW9uPV9fZG9jX18pCiAgICBwYXJzZXIuYWRkX2FyZ3VtZW50KCJwYWNrYWdlIiwgdHlwZT1QYXRoKQogICAgcGFyc2VyLmFkZF9hcmd1bWVudCgid29ya3NwYWNlIiwgdHlwZT1QYXRoKQogICAgYXJncyA9IHBhcnNlci5wYXJzZV9hcmdzKCkKICAgIHByZXBhcmUoYXJncy5wYWNrYWdlLnJlc29sdmUoKSwgYXJncy53b3Jrc3BhY2UucmVzb2x2ZSgpKQo=", "5646a97513657030d4d48052ccd7fe2e36474a3ce169260603409032cd398be5"], "forward_tail.hpp": ["I3ByYWdtYSBvbmNlCiNpbmNsdWRlIDxjbWF0aD4KCm5hbWVzcGFjZSB3Z2FpCnsKLy8gSW5wdXQgaXMgdGhlIGxpdmUgcGFkZGVkIGZvb3RwcmludCwgZXhwcmVzc2VkIGluIGJhc2VfbGluay4KdGVtcGxhdGU8Y2xhc3MgUG9seWdvbj4KUG9seWdvbiBwcmVkaWN0aW9uKFBvbHlnb24gYm9keSwgZG91YmxlIHZ4KQp7CiAgaWYgKCFzdGQ6OmlzZmluaXRlKHZ4KSB8fCB2eCA8PSAwLjAgfHwgYm9keS5zaXplKCkgIT0gNCkgewogICAgcmV0dXJuIGJvZHk7CiAgfQogIGNvbnN0IGRvdWJsZSBwYWQgPSBib2R5WzBdLnggLSAyLjk1OwogIGlmICghc3RkOjppc2Zpbml0ZShwYWQpIHx8IHBhZCA8IDAuMCkgewogICAgcmV0dXJuIGJvZHk7CiAgfQogIGZvciAoaW50IGkgPSAwOyBpIDwgNDsgKytpKSB7CiAgICBjb25zdCBhdXRvICYgcCA9IGJvZHlbaV07CiAgICBjb25zdCBkb3VibGUgeCA9IGkgPCAyID8gMi45NSArIHBhZCA6IC0yLjU1IC0gcGFkOwogICAgY29uc3QgZG91YmxlIHkgPSAoaSA9PSAwIHx8IGkgPT0gMyA/IC0xIDogMSkgKiAoMS4wNSArIHBhZCk7CiAgICBpZiAoIXN0ZDo6aXNmaW5pdGUocC54KSB8fCAhc3RkOjppc2Zpbml0ZShwLnkpIHx8CiAgICAgIHN0ZDo6YWJzKHAueCAtIHgpID4gMWUtNiB8fCBzdGQ6OmFicyhwLnkgLSB5KSA+IDFlLTYpCiAgICB7CiAgICAgIHJldHVybiBib2R5OwogICAgfQogIH0KICBhdXRvIGxlZnQgPSBib2R5WzJdOwogIGF1dG8gcmlnaHQgPSBib2R5WzNdOwogIGxlZnQueCA9IHJpZ2h0LnggPSAtMS4wNSAtIHBhZDsKICAvLyBSZXRhaW4gMTUgY20gYmV5b25kIHRoZSBtZWFzdXJlZCA0MCBjbSBoYWxmIHdpZHRoLCBwbHVzIGNvc3RtYXAgcGFkZGluZy4KICBib2R5WzJdLnkgPSAwLjU1ICsgcGFkOwogIGJvZHlbM10ueSA9IC1ib2R5WzJdLnk7CiAgYm9keS5pbnNlcnQoYm9keS5iZWdpbigpICsgMiwgbGVmdCk7CiAgYm9keS5wdXNoX2JhY2socmlnaHQpOwogIHJldHVybiBib2R5Owp9Cn0gIC8vIG5hbWVzcGFjZSB3Z2FpCg==", "c40b42b1b1b024a2f9434bc70e335f57053fdaf991c3573cdf94e1f738a72ef8"], "global_departure.hpp": ["I3ByYWdtYSBvbmNlCiNpbmNsdWRlICJmb3J3YXJkX3RhaWwuaHBwIgojaW5jbHVkZSA8YWxnb3JpdGhtPgojaW5jbHVkZSA8Y21hdGg+CiNpbmNsdWRlIDx2ZWN0b3I+CgpuYW1lc3BhY2Ugd2dhaQp7Ci8vIE9ubHkgdXNlZCBvbiBhIHJlamVjdGVkIEh5YnJpZC1BKiBzdGFydC4gQWxsIGNvb3JkaW5hdGVzIGFyZSBiYXNlX2xpbmsgaW4gbWFwIG1ldHJlcy4Kc3RydWN0IERlcGFydHVyZQp7CiAgdW5zaWduZWQgaW50IG14ID0gMCwgbXkgPSAwOwogIGRvdWJsZSBzdHJhaWdodCA9IDAsIHggPSAwLCB5ID0gMDsKfTsKCi8vIFNjYW4gdGhlICpmaWxsZWQqIHN3ZXB0IHBvbHlnb24sIGluY2x1ZGluZyBjZWxsIGV4dGVudCwgbm90IGp1c3QgaXRzIHZlcnRpY2VzLgovLyBUaGUgdHdvIG9ibGlxdWUgc2lkZXMgcnVuIGZyb20gdGhlIHBhZGRlZCBzaG91bGRlciB0byB0aGUgcGFkZGVkIHJlYXIgY29ybmVycy4KLy8gQSBjZWxsIGlzIHJlamVjdGVkIHVubGVzcyBhIHNlcGFyYXRpbmcgYXhpcyBwcm92ZXMgaXQgbGllcyBvdXRzaWRlIHRoZSBzd2VlcC4KdGVtcGxhdGU8Y2xhc3MgR3JpZD4KYm9vbCBzd2VlcCgKICBHcmlkICYgZ3JpZCwgZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LCBkb3VibGUgcGFkLCBkb3VibGUgbGVuZ3RoLAogIGJvb2wgdGFwZXJlZCwgZG91YmxlICYgdGFpbF9jbGVhcmFuY2UpCnsKICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogIGNvbnN0IGRvdWJsZSByZXMgPSBncmlkLmdldFJlc29sdXRpb24oKSwgaGFsZiA9IHJlcyAqIDAuNTsKICBjb25zdCBkb3VibGUgcmVhciA9IC0yLjU1IC0gcGFkLCBmcm9udCA9IDIuOTUgKyBwYWQgKyBsZW5ndGgsIHdpZHRoID0gMS4wNSArIHBhZDsKICBjb25zdCBkb3VibGUgbWlkID0gKGZyb250ICsgcmVhcikgKiAwLjUsIHNwYW4gPSAoZnJvbnQgLSByZWFyKSAqIDAuNTsKICBjb25zdCBkb3VibGUgZHggPSBzdGQ6OmFicyhjKSAqIHNwYW4gKyBzdGQ6OmFicyhzKSAqIHdpZHRoOwogIGNvbnN0IGRvdWJsZSBkeSA9IHN0ZDo6YWJzKHMpICogc3BhbiArIHN0ZDo6YWJzKGMpICogd2lkdGg7CiAgdW5zaWduZWQgaW50IHgwLCB5MCwgeDEsIHkxOwogIGlmICghZ3JpZC53b3JsZFRvTWFwKHggKyBtaWQqYyAtIGR4IC0gMWUtOCwgeSArIG1pZCpzIC0gZHkgLSAxZS04LCB4MCwgeTApIHx8CiAgICAhZ3JpZC53b3JsZFRvTWFwKHggKyBtaWQqYyArIGR4ICsgMWUtOCwgeSArIG1pZCpzICsgZHkgKyAxZS04LCB4MSwgeTEpKQogIHsKICAgIHJldHVybiBmYWxzZTsKICB9CiAgY29uc3QgZG91YmxlIGV4dGVudCA9IGhhbGYgKiAoc3RkOjphYnMoYykgKyBzdGQ6OmFicyhzKSkgKyAxZS04OwogIGZvciAodW5zaWduZWQgaW50IGogPSB5MDsgaiA8PSB5MTsgKytqKSB7CiAgICBmb3IgKHVuc2lnbmVkIGludCBpID0geDA7IGkgPD0geDE7ICsraSkgewogICAgICBjb25zdCBhdXRvIGNvc3QgPSBncmlkLmdldENvc3QoaSwgaik7CiAgICAgIGlmIChjb3N0IDwgMjUzKSB7Y29udGludWU7fQogICAgICBkb3VibGUgd3gsIHd5OwogICAgICBncmlkLm1hcFRvV29ybGQoaSwgaiwgd3gsIHd5KTsKICAgICAgY29uc3QgZG91YmxlIHUgPSBjKih3eC14KSArIHMqKHd5LXkpLCB2ID0gLXMqKHd4LXgpICsgYyood3kteSk7CiAgICAgIGlmICh1ICsgZXh0ZW50IDwgcmVhciB8fCB1IC0gZXh0ZW50ID4gZnJvbnQgfHwgc3RkOjphYnModikgLSBleHRlbnQgPiB3aWR0aCkgewogICAgICAgIGNvbnRpbnVlOwogICAgICB9CiAgICAgIC8vIEluc2NyaWJlZCBpbmZsYXRpb24gaXMgYSBjZW50cmUgY29uc3RyYWludCwgbm90IGEgc2Vjb25kIGZvb3RwcmludCBwYWRkaW5nLgogICAgICBpZiAoY29zdCA9PSAyNTMpIHsKICAgICAgICBpZiAoc3RkOjphYnModikgPD0gZXh0ZW50ICYmIHUgPj0gLWV4dGVudCAmJiB1IDw9IGxlbmd0aCArIGV4dGVudCkge3JldHVybiBmYWxzZTt9CiAgICAgICAgY29udGludWU7CiAgICAgIH0KICAgICAgaWYgKCF0YXBlcmVkIHx8IGNvc3QgPT0gMjU1KSB7cmV0dXJuIGZhbHNlO30KICAgICAgLy8gSW4gZm9yd2FyZCB0cmFuc2xhdGlvbiB0aGUgd2lkZXN0IHNlY3Rpb24gYXQgZWFjaCBmaXhlZCB3b3JsZCBwb2ludAogICAgICAvLyBvY2N1cnMgYXQgdGhlIHN0YXJ0LiBCb3RoIHNsb3BpbmcgZWRnZXMgdGhlcmVmb3JlIHN0YXkgYXQgdGhlIHN0YXJ0LgogICAgICBjb25zdCBkb3VibGUgc2xvcGUgPSAodSAtIHJlYXIpIC8gMy4wOwogICAgICBpZiAoc3RkOjphYnModikgLSBleHRlbnQgPD0gMC41NSArIHBhZCArIHNsb3BlICsgZXh0ZW50IC8gMy4wKSB7cmV0dXJuIGZhbHNlO30KICAgICAgdGFpbF9jbGVhcmFuY2UgPSBzdGQ6Om1heCh0YWlsX2NsZWFyYW5jZSwgdSArIGV4dGVudCAtIHJlYXIpOwogICAgfQogIH0KICByZXR1cm4gdHJ1ZTsKfQoKdGVtcGxhdGU8Y2xhc3MgR3JpZCwgY2xhc3MgUG9seWdvbiwgY2xhc3MgQ2hlY2tlcj4KYm9vbCBmaW5kRGVwYXJ0dXJlKAogIEdyaWQgJiBncmlkLCBjb25zdCBQb2x5Z29uICYgYm9keSwgZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LAogIGRvdWJsZSBneCwgZG91YmxlIGd5LCB1bnNpZ25lZCBpbnQgYmluLCBkb3VibGUgYmluX3NpemUsCiAgQ2hlY2tlciAmIGNoZWNrZXIsIERlcGFydHVyZSAmIG91dCkKewogIGNvbnN0IGRvdWJsZSByZXMgPSBncmlkLmdldFJlc29sdXRpb24oKTsKICBpZiAoIXN0ZDo6aXNmaW5pdGUoeWF3KSB8fCAhc3RkOjppc2Zpbml0ZSh4KSB8fCAhc3RkOjppc2Zpbml0ZSh5KSB8fAogICAgIXN0ZDo6aXNmaW5pdGUoZ3gpIHx8ICFzdGQ6OmlzZmluaXRlKGd5KSB8fCAhc3RkOjppc2Zpbml0ZShiaW5fc2l6ZSkgfHwKICAgICEocmVzID49IDAuMDEgJiYgcmVzIDw9IDAuMTApIHx8ICEoYmluX3NpemUgPiAwICYmIGJpbl9zaXplIDw9IDAuMTApIHx8CiAgICBib2R5LnNpemUoKSAhPSA0IHx8IHByZWRpY3Rpb24oYm9keSwgMS4wKS5zaXplKCkgIT0gNikKICB7CiAgICByZXR1cm4gZmFsc2U7CiAgfQogIGNvbnN0IGRvdWJsZSBwYWQgPSBib2R5WzBdLnggLSAyLjk1OwogIGlmIChwYWQgPiAwLjMwKSB7cmV0dXJuIGZhbHNlO30KICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogIGNvbnN0IGRvdWJsZSBhaGVhZCA9IChneC14KSpjICsgKGd5LXkpKnM7CiAgZG91YmxlIGNsZWFyID0gMDsKICAvLyBSZXF1aXJlIGV2aWRlbmNlIG9mIGEgbGV0aGFsIGNlbGwgc29sZWx5IGluIGFuIHVudXNlZCB0YWlsIGNvcm5lci4KICBpZiAoYWhlYWQgPD0gMCB8fCAhc3dlZXAoZ3JpZCwgeCwgeSwgeWF3LCBwYWQsIDAsIHRydWUsIGNsZWFyKSB8fCBjbGVhciA8PSAwKSB7CiAgICByZXR1cm4gZmFsc2U7CiAgfQogIGNvbnN0IGRvdWJsZSB0dXJuID0gc3RkOjphYnMoc3RkOjpyZW1haW5kZXIoYmluKmJpbl9zaXplIC0geWF3LCAyKnN0ZDo6YWNvcygtMS4wKSkpOwogIGlmICh0dXJuID4gYmluX3NpemUgKiAwLjUgKyAxZS01KSB7cmV0dXJuIGZhbHNlO30KICAvLyBJbmNsdWRlIHNuYXBwaW5nIHRvIHRoZSBtYXAgY2VsbCBjZW50cmUgYW5kIHRoZSBoZWFkaW5nIGJpbi4gVGhlIGxhc3QKICAvLyBwb3J0aW9uIGlzIGNoZWNrZWQgd2l0aCBhbiBleHBhbmRlZCBmdWxsIHJlY3RhbmdsZSwgbm90IHRoZSB0YXBlcmVkIGh1bGwuCiAgY29uc3QgZG91YmxlIG1hcmdpbiA9IHJlcypzdGQ6OnNxcnQoMC41KSArIHN0ZDo6aHlwb3QoMi45NStwYWQsIDEuMDUrcGFkKSp0dXJuOwogIGNvbnN0IGRvdWJsZSBqb2luID0gc3RkOjptYXgoMC4zMCwgNipyZXMpOwogIG91dC5zdHJhaWdodCA9IGNsZWFyICsgbWFyZ2luICsgcmVzOwogIGNvbnN0IGRvdWJsZSBkaXN0YW5jZSA9IG91dC5zdHJhaWdodCArIGpvaW47CiAgaWYgKGRpc3RhbmNlID4gMi4yIHx8IGRpc3RhbmNlICsgcmVzID4gYWhlYWQgfHwKICAgICFzd2VlcChncmlkLCB4LCB5LCB5YXcsIHBhZCwgb3V0LnN0cmFpZ2h0LCB0cnVlLCBjbGVhcikgfHwKICAgICFzd2VlcChncmlkLCB4ICsgb3V0LnN0cmFpZ2h0KmMsIHkgKyBvdXQuc3RyYWlnaHQqcywgeWF3LCBwYWQgKyBtYXJnaW4sIGpvaW4sIGZhbHNlLCBjbGVhcikgfHwKICAgICFncmlkLndvcmxkVG9NYXAoeCArIGRpc3RhbmNlKmMsIHkgKyBkaXN0YW5jZSpzLCBvdXQubXgsIG91dC5teSkgfHwKICAgIGNoZWNrZXIuaW5Db2xsaXNpb24oc3RhdGljX2Nhc3Q8ZmxvYXQ+KG91dC5teCksIHN0YXRpY19jYXN0PGZsb2F0PihvdXQubXkpLAogICAgICBzdGF0aWNfY2FzdDxmbG9hdD4oYmluKSwgZmFsc2UpKQogIHsKICAgIHJldHVybiBmYWxzZTsKICB9CiAgZ3JpZC5tYXBUb1dvcmxkKG91dC5teCwgb3V0Lm15LCBvdXQueCwgb3V0LnkpOwogIHJldHVybiB0cnVlOwp9CgovLyBQcmVwZW5kIG9ubHkgdG8gYSBjb21wbGV0ZWQgcGxhbi4gS2VlcCB0aGUgZXhhY3Qgc3RhcnQgYW5kIHRoZSBTbWFjIGpvaW4KLy8gb25jZSBlYWNoLiBObyBzaG9ydGN1dCBvciBzbW9vdGhpbmcgYWNyb3NzIHRoZSB2ZXJpZmllZCBkZXBhcnR1cmUuCnRlbXBsYXRlPGNsYXNzIFBhdGgsIGNsYXNzIFBvc2U+CmJvb2wgcHJlcGVuZERlcGFydHVyZSgKICBQYXRoICYgcGxhbiwgY29uc3QgUG9zZSAmIHN0YXJ0LCBjb25zdCBEZXBhcnR1cmUgJiBkLCBkb3VibGUgeWF3LCBkb3VibGUgcmVzKQp7CiAgaWYgKHBsYW4ucG9zZXMuc2l6ZSgpIDwgMikge3JldHVybiBmYWxzZTt9CiAgY29uc3QgYXV0byAmIHAgPSBwbGFuLnBvc2VzLmZyb250KCkucG9zZS5wb3NpdGlvbjsKICBjb25zdCBhdXRvICYgcSA9IHBsYW4ucG9zZXNbMV0ucG9zZS5wb3NpdGlvbjsKICBjb25zdCBkb3VibGUgYyA9IHN0ZDo6Y29zKHlhdyksIHMgPSBzdGQ6OnNpbih5YXcpOwogIGlmICghKHN0ZDo6aHlwb3QocC54LWQueCwgcC55LWQueSkgPCAxZS01KSB8fCAhKChxLngtcC54KSpjICsgKHEueS1wLnkpKnMgPiAwKSkgewogICAgcmV0dXJuIGZhbHNlOwogIH0KICBQb3NlIHBvc2UgPSBzdGFydDsKICBwb3NlLmhlYWRlciA9IHBsYW4uaGVhZGVyOwogIGNvbnN0IGRvdWJsZSB4ID0gc3RhcnQucG9zZS5wb3NpdGlvbi54LCB5ID0gc3RhcnQucG9zZS5wb3NpdGlvbi55OwogIGNvbnN0IGRvdWJsZSBheCA9IHggKyBkLnN0cmFpZ2h0KmMsIGF5ID0geSArIGQuc3RyYWlnaHQqczsKICBzdGQ6OnZlY3RvcjxQb3NlPiBwcmVmaXg7CiAgY29uc3QgaW50IG4gPSBzdGF0aWNfY2FzdDxpbnQ+KHN0ZDo6Y2VpbChkLnN0cmFpZ2h0L3JlcykpOwogIGNvbnN0IGludCBrID0gc3RhdGljX2Nhc3Q8aW50PihzdGQ6OmNlaWwoc3RkOjpoeXBvdChkLngtYXgsIGQueS1heSkvcmVzKSk7CiAgZm9yIChpbnQgaSA9IDA7IGkgPCBuK2s7ICsraSkgewogICAgY29uc3QgZG91YmxlIHQgPSBpIDwgbiA/IHN0YXRpY19jYXN0PGRvdWJsZT4oaSkvbiA6IHN0YXRpY19jYXN0PGRvdWJsZT4oaS1uKS9rOwogICAgcG9zZS5wb3NlLnBvc2l0aW9uLnggPSBpIDwgbiA/IHggKyAoYXgteCkqdCA6IGF4ICsgKGQueC1heCkqdDsKICAgIHBvc2UucG9zZS5wb3NpdGlvbi55ID0gaSA8IG4gPyB5ICsgKGF5LXkpKnQgOiBheSArIChkLnktYXkpKnQ7CiAgICBwcmVmaXgucHVzaF9iYWNrKHBvc2UpOwogIH0KICBwbGFuLnBvc2VzLmluc2VydChwbGFuLnBvc2VzLmJlZ2luKCksIHByZWZpeC5iZWdpbigpLCBwcmVmaXguZW5kKCkpOwogIHJldHVybiB0cnVlOwp9Cn0gIC8vIG5hbWVzcGFjZSB3Z2FpCg==", "3bf7ecc417dd163dc340c93cdfa5db9b78e06e812909bcb5795af70679d7f5dd"], "lattice_sweep.hpp": ["I3ByYWdtYSBvbmNlCiNpbmNsdWRlIDxhbGdvcml0aG0+CiNpbmNsdWRlIDxjbWF0aD4KI2luY2x1ZGUgPHN0ZGV4Y2VwdD4KI2luY2x1ZGUgPHZlY3Rvcj4KCm5hbWVzcGFjZSB3Z2FpCnsKLy8gQSBwZXItcGxhbiBpbmRleCBvZiBsZXRoYWwgYW5kIHVua25vd24gY2VsbHMuIENvb3JkaW5hdGVzIHJlZmVyIHRvIGNlbGwKLy8gY2VudHJlcyAoYXMgaW4gU21hYykuIFRoZSBjb3N0bWFwIGlzIGxvY2tlZCBieSBjcmVhdGVQbGFuIGR1cmluZyBjb25zdHJ1Y3Rpb24uCmNsYXNzIExhdHRpY2VTd2VlcAp7CiAgZG91YmxlIHJlc18sIGZyb250XywgcmVhcl8sIGhhbGZfLCBzaGlmdF8sIHR1cm5fLCByZXZlcnNlXzsKICBpbnQgd2lkdGhfLCBoZWlnaHRfOwogIGJvb2wgc3RlcHBlZF8gPSBmYWxzZTsKICBkb3VibGUgcGFkZGluZ18gPSAwLjsKICBzdGQ6OnZlY3RvcjxzdGQ6OnZlY3RvcjxpbnQ+PiByb3dzXzsKCiAgYm9vbCBib3goZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LCBkb3VibGUgbG93LCBkb3VibGUgaGlnaCwKICAgIGRvdWJsZSBleHRyYSwgZG91YmxlIHhtaW4sIGRvdWJsZSB4bWF4KSBjb25zdAogIHsKICAgIGNvbnN0IGRvdWJsZSBjID0gc3RkOjpjb3MoeWF3KSwgcyA9IHN0ZDo6c2luKHlhdyk7CiAgICBjb25zdCBkb3VibGUgdSA9ICh4bWF4ICsgeG1pbikgLyAoMiAqIHJlc18pOwogICAgY29uc3QgZG91YmxlIHYgPSAoaGlnaCArIGxvdykgLyAoMiAqIHJlc18pOwogICAgeCArPSBjICogdSAtIHMgKiB2OwogICAgeSArPSBzICogdSArIGMgKiB2OwogICAgY29uc3QgZG91YmxlIGEgPSAoKHhtYXggLSB4bWluKSAqIC41ICsgZXh0cmEpIC8gcmVzXzsKICAgIGNvbnN0IGRvdWJsZSBiID0gKChoaWdoIC0gbG93KSAqIC41ICsgZXh0cmEpIC8gcmVzXzsKICAgIC8vIFNBVCBmb3IgYW4gb3JpZW50ZWQgcmVjdGFuZ2xlIGFuZCBjbG9zZWQgZ3JpZCBzcXVhcmVzLCBpbmNsdWRpbmcgY29udGFjdC4KICAgIGNvbnN0IGRvdWJsZSBkeCA9IHN0ZDo6YWJzKGMpKmEgKyBzdGQ6OmFicyhzKSpiICsgLjUwMDAxOwogICAgY29uc3QgZG91YmxlIGR5ID0gc3RkOjphYnMocykqYSArIHN0ZDo6YWJzKGMpKmIgKyAuNTAwMDE7CiAgICBpZiAoeC1keCA8PSAtMSB8fCB5LWR5IDw9IC0xIHx8IHgrZHggPj0gd2lkdGhfIHx8IHkrZHkgPj0gaGVpZ2h0Xykge3JldHVybiBmYWxzZTt9CiAgICBjb25zdCBpbnQgbGVmdCA9IHN0YXRpY19jYXN0PGludD4oc3RkOjpjZWlsKHgtZHgpKTsKICAgIGNvbnN0IGludCBsYXN0ID0gc3RhdGljX2Nhc3Q8aW50PihzdGQ6OmZsb29yKHkrZHkpKTsKICAgIGNvbnN0IGRvdWJsZSBoID0gLjUqKHN0ZDo6YWJzKGMpK3N0ZDo6YWJzKHMpKSArIC4wMDAwMTsKICAgIGZvciAoaW50IGogPSBzdGF0aWNfY2FzdDxpbnQ+KHN0ZDo6Y2VpbCh5LWR5KSk7IGogPD0gbGFzdDsgKytqKSB7CiAgICAgIGNvbnN0IGF1dG8gJiByb3cgPSByb3dzX1tqXTsKICAgICAgaWYgKHJvdy5lbXB0eSgpIHx8IHJvdy5iYWNrKCk8bGVmdCB8fCByb3cuZnJvbnQoKT54K2R4KSB7Y29udGludWU7fQogICAgICBhdXRvIGl0ID0gc3RkOjpsb3dlcl9ib3VuZChyb3cuYmVnaW4oKSxyb3cuZW5kKCksbGVmdCk7CiAgICAgIGZvciAoOyBpdCE9cm93LmVuZCgpICYmICppdDw9eCtkeDsgKytpdCkgewogICAgICAgIGlmIChzdGQ6OmFicygoKml0LXgpKmMrKGoteSkqcyk8PWEraCAmJgogICAgICAgICAgc3RkOjphYnMoKGoteSkqYy0oKml0LXgpKnMpPD1iK2gpIHtyZXR1cm4gZmFsc2U7fQogICAgICB9CiAgICB9CiAgICByZXR1cm4gdHJ1ZTsKICB9CgogIGJvb2wgY2xlYXIoZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LCBkb3VibGUgbG93LCBkb3VibGUgaGlnaCwgZG91YmxlIGV4dHJhKSBjb25zdAogIHsKICAgIGlmICghc3RlcHBlZF8pIHtyZXR1cm4gYm94KHgseSx5YXcsbG93LGhpZ2gsZXh0cmEsLXJlYXJfLGZyb250Xyk7fQogICAgY29uc3QgZG91YmxlIHNob3VsZGVyID0gLTEuMDUtcGFkZGluZ187CiAgICByZXR1cm4gYm94KHgseSx5YXcsbG93LGhpZ2gsZXh0cmEsc2hvdWxkZXIsZnJvbnRfKSAmJgogICAgICBib3goeCx5LHlhdyxsb3crLjY1LGhpZ2gtLjY1LGV4dHJhLC1yZWFyXyxzaG91bGRlcik7CiAgfQoKcHVibGljOgogIHRlbXBsYXRlPGNsYXNzIE1hcCwgY2xhc3MgUG9seWdvbj4KICBMYXR0aWNlU3dlZXAoY29uc3QgTWFwICYgbWFwLCBjb25zdCBQb2x5Z29uICYgZm9vdHByaW50LCBkb3VibGUgc2hpZnQsIGRvdWJsZSB0dXJuLCBkb3VibGUgcmV2ZXJzZT0yLikKICA6IHJlc18obWFwLmdldFJlc29sdXRpb24oKSksIGZyb250XygwKSwgcmVhcl8oMCksIGhhbGZfKDApLCBzaGlmdF8oc2hpZnQpLCB0dXJuXyh0dXJuKSwKICAgIHJldmVyc2VfKHJldmVyc2UpLCB3aWR0aF8obWFwLmdldFNpemVJbkNlbGxzWCgpKSwgaGVpZ2h0XyhtYXAuZ2V0U2l6ZUluQ2VsbHNZKCkpCiAgewogICAgZm9yIChjb25zdCBhdXRvICYgcCA6IGZvb3RwcmludCkgewogICAgICBmcm9udF89c3RkOjptYXgoZnJvbnRfLGRvdWJsZShwLngpKTsKICAgICAgcmVhcl89c3RkOjptYXgocmVhcl8sLWRvdWJsZShwLngpKTsKICAgICAgaGFsZl89c3RkOjptYXgoaGFsZl8sc3RkOjphYnMoZG91YmxlKHAueSkpKTsKICAgIH0KICAgIGlmICghKHN0ZDo6YWJzKHJlc18tLjA1KTwxZS02ICYmIHdpZHRoXz4wICYmIGhlaWdodF8+MCAmJgogICAgICBmcm9udF8+PTIuOTQ5OTkgJiYgcmVhcl8+PTIuNTQ5OTkgJiYgaGFsZl8+PTEuMDQ5OTkgJiYKICAgICAgc3RkOjppc2Zpbml0ZShmcm9udF8rcmVhcl8raGFsZl8rc2hpZnQrdHVybityZXZlcnNlKSAmJiBzaGlmdD49MCAmJiB0dXJuPj0wICYmIHJldmVyc2U+PTApKQogICAgewogICAgICB0aHJvdyBzdGQ6OnJ1bnRpbWVfZXJyb3IoIk1hbmV1dmVyTGF0dGljZSBpbnZhbGlkIHN3ZWVwIGNvbmZpZ3VyYXRpb24iKTsKICAgIH0KICAgIC8vIE1hdGNoIGV2ZXJ5IHZlcnRleCBvZiB0aGUgcGFkZGVkIGJhc2VfbGluayBwb2x5Z29uIGJlZm9yZSBuYXJyb3dpbmcuCiAgICAvLyBSZWN0YW5nbGVzIGFuZCB0aGlyZC1wYXJ0eSBvdXRsaW5lcyByZXRhaW4gdGhlaXIgY29tcGxldGUgYm91bmRpbmcgYm94LgogICAgcGFkZGluZ18gPSBmcm9udF8tMi45NTsKICAgIGNvbnN0IGRvdWJsZSBzaG91bGRlciA9IC0xLjA1LXBhZGRpbmdfLCB0YWlsID0gLjQwK3BhZGRpbmdfOwogICAgY29uc3QgZG91YmxlIGV4cGVjdGVkWzhdWzJdID0gewogICAgICB7ZnJvbnRfLC1oYWxmX30se2Zyb250XyxoYWxmX30se3Nob3VsZGVyLGhhbGZffSx7c2hvdWxkZXIsdGFpbH0sCiAgICAgIHstcmVhcl8sdGFpbH0sey1yZWFyXywtdGFpbH0se3Nob3VsZGVyLC10YWlsfSx7c2hvdWxkZXIsLWhhbGZffX07CiAgICBzdGVwcGVkXyA9IGZvb3RwcmludC5zaXplKCk9PTggJiYgcGFkZGluZ18+PS0xZS03ICYmCiAgICAgIHN0ZDo6YWJzKHJlYXJfLTIuNTUtcGFkZGluZ18pPDFlLTYgJiYgc3RkOjphYnMoaGFsZl8tMS4wNS1wYWRkaW5nXyk8MWUtNjsKICAgIGZvciAoc2l6ZV90IGk9MDsgc3RlcHBlZF8gJiYgaTw4OyArK2kpIHsKICAgICAgc3RlcHBlZF8gPSBzdGQ6OmFicyhmb290cHJpbnRbaV0ueC1leHBlY3RlZFtpXVswXSk8MWUtNiAmJgogICAgICAgIHN0ZDo6YWJzKGZvb3RwcmludFtpXS55LWV4cGVjdGVkW2ldWzFdKTwxZS02OwogICAgfQogICAgLy8gUGFkZGVkIE5hdjIgZm9vdHByaW50IGFscmVhZHkgY29udGFpbnMgZ2xvYmFsIHBhZGRpbmcuCiAgICB0dXJuXz1zdGQ6Om1heCgwLix0dXJuLXN0ZDo6bWluKHtmcm9udF8tMi45NSxyZWFyXy0yLjU1LGhhbGZfLTEuMDV9KSk7CiAgICByb3dzXy5yZXNpemUoaGVpZ2h0Xyk7CiAgICBjb25zdCBhdXRvICogZGF0YT1tYXAuZ2V0Q2hhck1hcCgpOwogICAgZm9yIChpbnQgaj0wOyBqPGhlaWdodF87ICsraikgewogICAgICBmb3IgKGludCBpPTA7IGk8d2lkdGhfOyArK2kpIHsKICAgICAgICBpZiAoZGF0YVtqKndpZHRoXytpXT49MjU0KSB7cm93c19bal0ucHVzaF9iYWNrKGkpO30KICAgICAgfQogICAgfQogIH0KCiAgLy8gUG9zaXRpdmUgdHJhdmVsIHJlc2V0cyB0aGUgcmV2ZXJzZSBidWRnZXQuIFNoaWZ0cyBhbmQgc3BpbnMgZG8gbm90LgogIHN0YXRpYyBkb3VibGUgdHJhdmVsKGRvdWJsZSB5YXcsIGRvdWJsZSBkeCwgZG91YmxlIGR5LCBkb3VibGUgbGVuZ3RoKQogIHsKICAgIGNvbnN0IGRvdWJsZSBhbG9uZz1keCpzdGQ6OmNvcyh5YXcpK2R5KnN0ZDo6c2luKHlhdyk7CiAgICByZXR1cm4gc3RkOjphYnMoYWxvbmcpPDFlLTQgPyAwLiA6IHN0ZDo6Y29weXNpZ24oc3RkOjptYXgobGVuZ3RoLHN0ZDo6aHlwb3QoZHgsZHkpKSxhbG9uZyk7CiAgfQogIGJvb2wgYWxsb3dzUmV2ZXJzZShkb3VibGUgbWV0cmVzKSBjb25zdCB7cmV0dXJuIG1ldHJlczw9cmV2ZXJzZV8rMWUtNzt9CgogIGJvb2wgdmFsaWQoZG91YmxlIHgsIGRvdWJsZSB5LCBkb3VibGUgeWF3LCBkb3VibGUgZHgsIGRvdWJsZSBkeSwgZG91YmxlIGVuZCkgY29uc3QKICB7CiAgICBpZiAoIXN0ZDo6aXNmaW5pdGUoeCt5K3lhdytkeCtkeStlbmQpKSB7cmV0dXJuIGZhbHNlO30KICAgIGNvbnN0IGRvdWJsZSBkZWx0YT1zdGQ6OmF0YW4yKHN0ZDo6c2luKGVuZC15YXcpLHN0ZDo6Y29zKGVuZC15YXcpKTsKICAgIGlmIChzdGQ6Omh5cG90KGR4LGR5KTwxZS00KSB7CiAgICAgIGNvbnN0IGludCBuPXN0ZDo6bWF4KDEsaW50KHN0ZDo6Y2VpbChzdGQ6OmFicyhkZWx0YSkqMTgwLzMuMTQxNTkyNjUzNTg5NzkzKSkpOwogICAgICBjb25zdCBkb3VibGUgcmFkaXVzPXN0ZDo6aHlwb3Qoc3RkOjptYXgoZnJvbnRfLHJlYXJfKSt0dXJuXyxoYWxmXyt0dXJuXyk7CiAgICAgIGNvbnN0IGRvdWJsZSBleHRyYT10dXJuXysyKnJhZGl1cypzdGQ6OnNpbihzdGQ6OmFicyhkZWx0YSkvKDQqbikpOwogICAgICBmb3IgKGludCBpPTA7IGk8bjsgKytpKSB7CiAgICAgICAgaWYgKCFjbGVhcih4LHkseWF3K2RlbHRhKihpKy41KS9uLC1oYWxmXyxoYWxmXyxleHRyYSkpIHtyZXR1cm4gZmFsc2U7fQogICAgICB9CiAgICB9IGVsc2UgaWYgKHN0ZDo6YWJzKGRlbHRhKTwxZS00ICYmIHN0ZDo6YWJzKGR4KnN0ZDo6Y29zKHlhdykrZHkqc3RkOjpzaW4oeWF3KSk8MWUtNCkgewogICAgICBjb25zdCBkb3VibGUgbGF0ZXJhbD1keSpzdGQ6OmNvcyh5YXcpLWR4KnN0ZDo6c2luKHlhdyk7CiAgICAgIGNvbnN0IGRvdWJsZSB0cmF2ZWw9bGF0ZXJhbCtzdGQ6OmNvcHlzaWduKHNoaWZ0XyxsYXRlcmFsKTsKICAgICAgcmV0dXJuIGNsZWFyKHgseSx5YXcsLWhhbGZfK3N0ZDo6bWluKDAuLHRyYXZlbCksaGFsZl8rc3RkOjptYXgoMC4sdHJhdmVsKSwwLik7CiAgICB9CiAgICByZXR1cm4gdHJ1ZTsgIC8vIE9yaWdpbmFsIFNtYWMgY2hlY2tzIHN0aWxsIGFwcGx5IHRvIGV2ZXJ5IG1vdGlvbi4KICB9Cn07CgovLyBPbmUgZGVmaW5pdGlvbiBpbiBub2RlX2xhdHRpY2UuY3BwLCBzaGFyZWQgYnkgdGhlIHBsdWdpbiBhbmQgc2VhcmNoIGxpYnJhcnkuCmNvbnN0IExhdHRpY2VTd2VlcCAqICYgYWN0aXZlU3dlZXAoKTsKc3RydWN0IFN3ZWVwU2NvcGUKewogIGNvbnN0IExhdHRpY2VTd2VlcCAqIHByZXZpb3VzOwogIGV4cGxpY2l0IFN3ZWVwU2NvcGUoY29uc3QgTGF0dGljZVN3ZWVwICogcCkgOiBwcmV2aW91cyhhY3RpdmVTd2VlcCgpKSB7YWN0aXZlU3dlZXAoKT1wO30KICB+U3dlZXBTY29wZSgpIHthY3RpdmVTd2VlcCgpPXByZXZpb3VzO30KfTsKfSAgLy8gbmFtZXNwYWNlIHdnYWkK", "f05d2e62624ee4120914b62725b94d0092c964ddb643291ed38659bc1914b086"]}

if __name__ == '__main__':
    for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(sig,interrupted)
    try:
        main(PAYLOAD)
    except Exception as e:
        print('操作未完成',str(e))
        sys.exit(1)
WGAI_PYTHON
