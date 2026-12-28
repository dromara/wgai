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

