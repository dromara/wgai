# 扒粮机导航更新手册 · 2026-12-21

> 2026-12-29 起本机型按[八点轮廓更新](SWEEP-zh.md)核对尺寸、参数和版本。下文的矩形、尾角特例和旧版验收只保留作历史参考。

本版需要同步更新 Java 业务包、JavaAI 页面、Smac 全局规划器及 RPP 局部控制器。前一版仅调 RPP，不能解决全局起点被拒绝。请从未打补丁的同版本源码生成两个覆盖包。车尾尺寸以此机型为限，若设备附件或升降姿态超出轮廓，请勿部署此版本。

适用项目 wgai-system-biz、wgai-system-start、JavaAI 与 ROS 2 Humble。本文按当前源码编写。现场 Java 服务名、安装目录、域名、ROS 命名空间和 Nav2 版本尚未核实。压缩包仅含手册、规划器与控制器补丁源码与几何测试，不含可直接运行的 JAR、dist、Nav2 源码或 Linux 动态库。

## 1　这次改动与边界

| 项目 | 预期行为 |
|---|---|
| 坐标 | 选点、目标、演示以底盘中心为准，扒粮口为 +X，左侧为 +Y。雷达在底盘坐标 (2.45, -0.15) 米。历史雷达路线由程序转换，不要手动再平移一次。|
| 一键回车位 | 使用当前有效定位，前往本地图保存的接入点再执行入库。无需先完成演示。缺接入点、路径不通或定位不可靠时可能拒绝执行。|
| 演示 | 车在车位，选目标，预览去回程，执行出发、到目标和返回。旧预览重新计算，保留原路线数据。|
| 车体矩形 | X 为 -2.55 到 +2.95，Y 为 ±1.05 米，底盘中心与整机几何中心相差 0.20 米。全局及局部地图配置和静态入库扫掠保留矩形。Java 普通导航仅在起点矩形尾角占用、前进轮廓无占用时允许请求前进路线，驶离后恢复矩形。|
| Smac 全局起步 | 原起点检查失败时，仅限有明确矩形尾角占用、目标在前方，且前进轮廓连续扫掠安全。接入距离按占用深度和栅格误差计算，最多 2.2 m。先确认整条路径可用，再返回包含真实起点的路线，接入前恢复完整矩形。未知区域、实体碰撞、越界、后段无路径或接入后立即倒车均不返回起步段。|
| RPP 局部检查 | RPP 当前点和未来采样点请求前进时，从底盘后缘 X=-1.05、半宽 1.05 线性收至 X=-2.55、半宽 0.55 米。尾端实际半宽 0.40，另留 0.15，原有 padding 另计。相对旧矩形每侧最多收 0.50 米。|
| 不收窄情形 | 零线速度、倒车、非预期轮廓均维持原轮廓。起步时按控制器请求线速度判断，未读 PLC 实际轮速。独立入库动作若未走 RPP 就不受补丁影响。|
| 重规划 | 两份行为树移除按秒触发。首次、目标更新、恢复重入可重新规划。局部控制器仍在算速度和舵角，遇障可能先停车再恢复。|
| 无进展 | 上次移动超过 0.10 米后开始计时，窗口从 25 秒改为 32 秒。满舵换向实测 22 秒，若计时同时开始约余 10 秒。计时与舵角反馈未同步，连续打舵仍可能超时，真正卡住也可能更晚报错。|
| 规划时间 | 5 cm 网格，不降采样。单次搜索上限 18 秒，Java 等首条路径 22000 毫秒。后者与满舵 22 秒数值相同，作用互不相关。|

本次无需改 PLC、数据库表或手动迁移旧路线。未调整舵机转速，不能保证全局矩形能通过任意窄弯。建议分两次验收，先核对 Java 和页面，再同步验收 Smac 与 RPP。

## 2　更新前准备

1. 在维护窗口结束任务，确认车辆停稳，按现场规程隔离驱动，保留急停和防护。禁止在真实车辆连通时用模拟速度做注入测试。先在隔离环境复现。
2. 记录当前地图、车位、接入点、底盘位置和朝向，下载一次导航日志。备份现用 JAR、外置配置、整个前端目录、地图与路线数据、实际启动脚本及服务文件。备份放在应用加载路径以外。保留原版本的恢复方法。
3. 在 ROS 主机用实际启动账户查看环境。下面假设使用 Bash、默认节点名。若采用命名空间，按 ros2 node list 修改命令。使用与服务相同的 ROS_DOMAIN_ID 和中间件设置。

```bash
source /opt/ros/humble/setup.bash
source /home/lio_ws/install/setup.bash
ros2 node list
ros2 pkg prefix nav2_regulated_pure_pursuit_controller
systemctl cat robot-nav
systemctl show robot-nav -p ExecStart -p User -p FragmentPath
```

如果现场由终端 launch 管理，记录原启动命令和加载环境，跳过 systemd 操作。不要同时启动两套。备份下列生成文件，若首次安装文件尚不存在，记录缺失项。

```bash
backup="$HOME/wgai-nav-backup-$(date +%Y%m%d-%H%M%S)"
mkdir -m 700 "$backup"
cp -a /home/ros/nav2_params_fastlio.yaml /home/ros/behavior_trees "$backup/"
printf '%s\n' "$backup"
```

## 3　第一阶段：更新业务程序和页面

### 3.1 Windows 构建机

以下为源码构建示例。使用项目已验证的 JDK、Maven、Node 和锁文件依赖。构建前确认没有混入无关改动。各步成功后再继续。当前工作区旧 target 文件不能当作本次交付物。

```powershell
Set-Location E:\JAVAHOME\JAVA_AI
mvn -pl wgai-module-system/wgai-system-start -am clean package -DskipTests
Get-ChildItem .\wgai-module-system\wgai-system-start\target\*.jar
Get-ChildItem .\wgai-module-system\wgai-system-biz\target\*.jar
jar tf .\wgai-module-system\wgai-system-start\target\wgai-system-start-3.4.3.jar | Select-String 'BOOT-INF/lib/wgai-system-biz|BOOT-INF/classes/application.yml'
Set-Location E:\JAVAHOMEVUE\JavaAI
npm run build
Get-ChildItem .\dist
```

3.4.3 为工作区所见版本，替换为实际构建文件名。示例打包跳过测试，不能替代后续验收。打包前核对 .env.production 和 public/static/config.js，发布后检查浏览器网络请求实际指向本车后端。勿把开发环境地址直接用于现场。

### 3.2 现场发布

1. 保持 ROS 导航栈在线且无任务，按现场原有方式停止 Java 服务。当前 POM 使用 Spring Boot 打包。若启动包中包含 BOOT-INF/lib/wgai-system-biz-*.jar，替换整份 wgai-system-start 启动包。若现场实际使用外置 lib 的精简包，按原打包流程更新匹配版本的业务 JAR 和配置，勿混装两套，不要把新旧同名依赖并放在 lib。
2. 对照下面的值检查实际生效的外置配置、激活 profile、服务环境变量和启动参数。已有同名节点只改对应键，不要在文件末尾重复添加 ros 或 plc，也不要用开发配置覆盖现场连接信息。此次从前一版升级主要改 progress-allowance-s。plc.maneuver 下的首条路径等待仅供核对，不改 PLC 点位和下发逻辑。

```yaml
ros:
  nav2:
    max-planning-time-s: 18.0
    progress-allowance-s: 32.0
    footprint-padding: 0.15
plc:
  maneuver:
    plan-timeout-ms: 22000
```

3. 重启 Java，确认后端、ROS 桥接、导航栈可用。发布 dist 内完整内容到原网站根目录，保留现场专用运行配置。强制刷新页面，检查地图名、车位和路线。首次验收请勿点击开始演示。
4. 在导航页点「选择地图」或「切换地图」，重新选中当前正确地图并确认。等加载成功。后端 POST /api/map/load 成功后会更新 last_used 链接并写下列三个文件。仅重启 Java 时若 YAML 已存在会跳过生成。页面地图热切换成功也不代表运行中的 Nav2 已读入新参数。

```bash
cd /home/ros
stat nav2_params_fastlio.yaml behavior_trees/navigate_{to_pose,through_poses}_no_spin.xml
grep -nE 'movement_time_allowance|required_movement_radius|footprint:|footprint_padding|use_collision_detection|default_nav_|max_planning_time|downsample_costmap' nav2_params_fastlio.yaml
grep -nE 'GoalUpdatedController|RateController|ComputePath|FollowPath' behavior_trees/navigate_{to_pose,through_poses}_no_spin.xml
```

核对两份 XML 都有 GoalUpdatedController、规划和 FollowPath 节点，均无 RateController。YAML 中两个 footprint 都应为以下顺序，碰撞检测为 true。若仍为八点或旧计时，先排查 Java 版本、外置参数、地图加载结果和写权限。手改生成文件会在下一次加载地图时丢失。

```text
[[2.950, -1.050], [2.950, 1.050], [-2.550, 1.050], [-2.550, -1.050]]
```

5. 确认车辆仍处于维护状态后重启现场导航栈。通过 systemd 托管时使用以下命令。终端启动时按原流程停止再重新执行原命令。

```bash
sudo systemctl restart robot-nav
systemctl status robot-nav --no-pager
journalctl -u robot-nav -n 100 --no-pager
```

### 3.3 检查运行值

```bash
ros2 lifecycle get /controller_server
ros2 lifecycle get /bt_navigator
ros2 param get /controller_server progress_checker.movement_time_allowance
ros2 param get /controller_server progress_checker.required_movement_radius
ros2 param get /controller_server FollowPath.use_collision_detection
ros2 param get /controller_server FollowPath.plugin
ros2 param get /local_costmap/local_costmap footprint
ros2 param get /global_costmap/global_costmap footprint
ros2 param get /bt_navigator default_nav_to_pose_bt_xml
ros2 param get /bt_navigator default_nav_through_poses_bt_xml
ros2 param get /planner_server GridBased.max_planning_time
```

应为 active、active、32.0、0.10、true、RegulatedPurePursuitController、两个四角矩形、上面两份 XML 的绝对路径、18.0。若参数不同，检查 launch 实际加载文件和覆盖参数。若提示 GoalUpdatedController 未注册，检查本机行为树插件配置和版本，恢复已验证版本后再排查。确认定位有效且车身与实物一致。至此标准 RPP 仍按矩形预测，可以独立验收等舵和重规划。

## 4　第二阶段 · 同步部署 Smac 与 RPP

本阶段需 Linux、匹配的 ROS 2 Humble 开发环境、Python 3、C++ 编译器和 colcon。先在与现场相同的隔离环境验证。严禁直接覆盖 /opt/ros 下的库。若不做此阶段，全局起点拦截逻辑不会改变。

### 4.1 准备同版本源码

解压交付包。以下示例假定补丁目录为 $HOME/nav2-forward-tail。把路径换成解压后的实际位置。新终端只加载原有环境，不加载旧补丁。确认现场软件来源和版本。

```bash
source /opt/ros/humble/setup.bash
source /home/lio_ws/install/setup.bash
pkg=nav2_regulated_pure_pursuit_controller
smac=nav2_smac_planner
smac_prefix="$(ros2 pkg prefix "$smac")"
grep '<version>' "$smac_prefix/share/$smac/package.xml"
prefix="$(ros2 pkg prefix "$pkg")"
echo "$prefix"
grep '<version>' "$prefix/share/$pkg/package.xml"
command -v colcon python3 c++
```

优先取原车构建所用的完整 navigation2 源码及相同提交。若使用官方发行版，可从 [Navigation2 发布记录](https://github.com/ros-navigation/navigation2/releases) 找对应版本，在构建机解压。离线设备可经受控介质传入。版本号相同仍需核对厂家补丁、架构和依赖。不要直接拿最新分支或只复制已安装的 share 目录。

### 4.2 生成并构建独立工作区

```bash
cd "$HOME/nav2-forward-tail"
NAV2_SRC="$HOME/navigation2"   # 换成实际解压的源码根目录
src="$NAV2_SRC/$pkg"
grep '<version>' "$NAV2_SRC/$smac/package.xml" "$smac_prefix/share/$smac/package.xml"
test -f "$NAV2_SRC/$smac/src/smac_planner_hybrid.cpp" && echo "Smac source OK"
ws="$HOME/wgai_smac_rpp_ws"       # 须为尚不存在的新目录
grep '<version>' "$src/package.xml" "$prefix/share/$pkg/package.xml"
test -f "$src/src/regulated_pure_pursuit_controller.cpp" && echo "source OK"
```

分别比较两包的源码和已安装版本，确认显示 source OK。以下各行依次执行，出现错误立即停止，不用旧目录中的产物继续。若已有工作区，改用新名字并同步修改后面的路径。

```bash
c++ -std=c++14 test.cpp -o ./wgai_tail_check
./wgai_tail_check && echo "geometry PASS"
c++ -std=c++14 test_global.cpp -o ./wgai_global_check
./wgai_global_check
python3 prepare_overlay.py "$src" "$ws"
grep -nE 'findDeparture|prependDeparture|setStart' "$ws/src/$smac/src/smac_planner_hybrid.cpp"
grep -nE 'wgai::prediction|projected_vx|orientation\), linear_vel|curr_pose.theta, linear_vel' "$ws/src/$pkg/src/regulated_pure_pursuit_controller.cpp"
cd "$ws"
colcon build --packages-select "$pkg" "$smac" --allow-overriding "$pkg" "$smac"
colcon test --packages-select "$pkg" "$smac"
colcon test-result --verbose
source "$ws/install/local_setup.bash"
ros2 pkg prefix "$pkg"
ros2 pkg prefix "$smac"
realpath "$ws/install/local_setup.bash"
```

补丁脚本在新工作区复制两个包。Smac 校验起步段并与完整矩形规划结果拼接。RPP 的，当前位姿和未来位姿均传入请求线速度，未提供速度的三参数调用仍检查完整矩形。遇到不匹配的源码结构会拒绝生成。若 colcon 不支持 --allow-overriding，先核实工具版本及工作区覆盖支持。构建和测试通过后，包路径应位于新工作区 install 下。先用独立仿真环境执行第 5 节。不要将 Windows 几何单测通过视作 ROS 联调通过。

### 4.3 接入真正的启动环境

1. 从 systemctl cat robot-nav 确认 ExecStart 实际执行的脚本。终端启动则确认原 launch 命令。记录上一节 realpath 的绝对路径，确认服务账户有权限读取整个工作区。
2. 如果使用 Bash 启动脚本，在原 ROS、lio_ws 等环境加载完成后、执行 launch 之前插入以下一行。路径必须换成上步输出，勿将示例占位符原样复制。若服务直接启动可执行文件，使用现场维护的 Bash 启动包装脚本保留原命令及全部参数。只在个人终端 source 不会改变已运行的 systemd 服务。

```bash
source /实际绝对路径/wgai_smac_rpp_ws/install/local_setup.bash || exit 1
```

3. 仅修改脚本无需 daemon-reload。若修改了 unit 或 drop-in，先执行 sudo systemctl daemon-reload。按第 3.2 节重启一次导航栈，复核第 3.3 节。此次仅换库，不需要重复生成 YAML。
4. 检查进程实际映射。使用组件容器时分别选择承载 planner_server 和 controller_server 的容器 PID，并对两个 PID 执行检查。把下面的 12345 替换为真实 PID。

```bash
ps -eo pid,args | grep -E 'planner_server|controller_server|component_container'
pid=12345
sudo grep -E 'smac_planner|regulated_pure_pursuit' "/proc/$pid/maps" | awk '{print $NF}' | sort -u
```

期望规划器和控制器的 .so 均来自新工作区。若仍只显示原安装路径，检查服务用户、加载顺序和是否启动了另一套进程。若同一组件加载了不同来源的两份库或文件显示 deleted，停止验收并查明原因。即使加载正确，页面和 costmap 仍显示矩形。是否真的收窄还需下列对照试验。

## 5　验收与故障定位

每次只改变一个条件，使用相同地图、起点、目标和姿态。分别记录第一阶段与第二阶段的结果。先在仿真中测完，实车验证由现场人员按设备安全规程在隔离空场低速进行，不以真实障碍物逼近车身来试碰撞。任何异常应按现场规程停机。

| 用例 | 通过条件 |
|---|---|
| 等舵 | 保持同一目标，模拟 +45° 到 -45° 静止 22 秒，随后在窗口内移动超过 0.10 米。未按秒替换路线，未因这一轮打舵触发无进展。|
| 真实受阻 | 仿真持续无位移超过 32 秒，观察进展失败或相应恢复日志。遇动态障碍仍应有碰撞保护，不能等满 32 秒才判断障碍。|
| 转向变化 | 对照 /plan、/cmd_vel、实际舵角和方向位。若路径未变而请求舵角仍来回跳，继续排查控制器、定位和底盘跟踪。不能只凭 ±45° 判断全局重算。|
| 全局起步 | 在仿真原图的旧矩形尾角放障碍，目标选在前方开阔处。应有 Verified forward tail departure 日志，/plan 从真实位姿开始，接入后继续前进。再分别测试前方堵塞、车尾实体占用、未知格、目标在后、接入后无路，不得仅执行前移。正常起点应走原流程。|
| 前进尾角 | 仅在仿真中，分别以起步和未来采样位姿坐标测，零 padding 时 X=-2.40 处半宽为 0.60。对照旧尾角、收窄后的边缘和底盘侧边，确保其他采样点没有同时碰到。考虑栅格和外扩。|
| 保护范围 | 倒车、零线速度、前端、底盘侧面仍按原边界；错误尺寸时回退原轮廓。确认定位异常、取消任务和急停按原流程生效。|
| 回车位与演示 | 先从车位外的可达位置验证一键回库，再从车位选目标试算往返。检查历史路线位置没有二次偏移，目标与底盘中心重合。|

故障排查可在页面先点「开始抓取导航日志 + FAST-LIO」，复现一次后结束下载 ZIP，标注时间、地图、目标和执行阶段。日志中区分规划请求、路径发布、控制指令和实际反馈。/plan 的消息条数本身不能证明重规划次数。

* Starting point in lethal space 表示规划起点被判不可用。先核对定位、底盘原点、完整矩形、外扩以及全局代价地图。若伴随 no verified forward departure，核对起步段及接入矩形是否安全。若出现 Rejected disconnected or reversing departure，检查后段连接及方向。若仍只有旧版报错，核对实际加载的规划器库和插件。
* Failed to make progress 优先查在线窗口、上次有效位移时间、舵角反馈和是否连续换向。
* detected collision ahead 需区分当前点与预测点，并核对障碍位置。仅凭这行日志无法断定是车尾。
* 一键回库若仍显示演示路线错误，核对浏览器请求、页面缓存、业务包版本以及是否选择了正确地图和入库路线。
* 规划器没有给出可行路径时，先检查接入点、姿态及转弯空间。勿通过关闭碰撞检测、擅减整车宽度或放大超时强行通行。

## 6　回退

1. 先停止任务并按现场规程隔离驱动。若仅第二阶段异常，恢复原启动脚本或撤销新增的环境加载行。若修改 unit，恢复原配置并 daemon-reload。重启导航，检查进程库路径恢复原值，第一阶段参数可保留。
2. 若第一阶段也需撤回，按备份恢复原启动包、匹配的业务依赖、外置配置和前端，恢复原 Nav2 YAML 和两份 XML。不要用新 Java 再次加载地图覆盖备份。核对原地图引用，按原顺序启动并验证在线参数、定位和车位。保留异常日志。
3. 记录版本、各项实测值和回退结果。未确认定位、碰撞保护及真实库路径前不恢复自动任务。

参考：[Humble Smac Hybrid](https://github.com/ros-navigation/navigation2/blob/humble/nav2_smac_planner/src/smac_planner_hybrid.cpp)、[Nav2 进展检测](https://docs.nav2.org/configuration/packages/nav2_controller-plugins/simple_progress_checker.html)、[Humble 行为树触发逻辑](https://github.com/ros-navigation/navigation2/blob/humble/nav2_behavior_tree/plugins/decorator/goal_updated_controller.cpp)、[Humble RPP 碰撞检查](https://github.com/ros-navigation/navigation2/blob/humble/nav2_regulated_pure_pursuit_controller/src/regulated_pure_pursuit_controller.cpp)、[colcon 覆盖包注意事项](https://colcon.readthedocs.io/en/released/user/overriding-packages.html)。
