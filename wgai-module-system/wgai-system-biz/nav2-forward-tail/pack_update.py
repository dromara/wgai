import base64,hashlib,json,sys
from pathlib import Path
d=Path(__file__).resolve().parent
files={}
for name in ('test_global.cpp','test.cpp','test_lattice.cpp','prepare_overlay.py','forward_tail.hpp','global_departure.hpp','lattice_sweep.hpp'):
    b=(d/name).read_text('utf8').encode()
    files[name]=(base64.b64encode(b).decode(),hashlib.sha256(b).hexdigest())
head="""#!/usr/bin/env bash
# WG-AI ROS2 Humble Smac + RPP. Use only on an isolated stationary machine.
set -eo pipefail
if [ "$EUID" -ne 0 ]; then echo '请使用 sudo bash /home/ros/update_nav.sh'; exit 1; fi
umask 022
cd /home/ros
log=$(mktemp /var/log/wgai-nav-XXXXXXXX.log)
echo "更新日志 $log"
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
python3 -I -u - "$@" 2>&1 <<'WGAI_PYTHON' | tee -a "$log"
"""
tail="""
if __name__ == '__main__':
    for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(sig,interrupted)
    try:
        main(PAYLOAD)
    except Exception as e:
        print('操作未完成',str(e))
        sys.exit(1)
WGAI_PYTHON
"""
out=d/'update_nav.sh'
if len(sys.argv)>1:
    b=Path(sys.argv[1]).read_bytes()
    files['nav2-pair.tar.xz']=(base64.b64encode(b).decode(),hashlib.sha256(b).hexdigest())
    out=d/'update_nav_lio.sh'
out.write_bytes((head+(d/'updater.py').read_text('utf8')+'\nPAYLOAD='+json.dumps(files)+'\n'+tail).encode())
print(out,out.stat().st_size)

