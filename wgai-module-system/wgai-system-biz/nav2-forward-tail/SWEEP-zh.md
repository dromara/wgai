# ManeuverLattice 扫掠检查更新

适用本项目整机 5.50 × 2.10 m、底盘 2.10 × 2.10 m、0.05 m 地图、ROS 2 Humble。环境检查、构建与回退参见[联合更新说明](UPDATE-zh.md)，车体尺寸以下文为准。此包为 Nav2 覆盖包源码和安装脚本，不含业务 JAR、前端 dist 或预编译动态库。

## 2026-12-29 八点轮廓更新

本节替代旧手册中的矩形和前进削角设置。以底盘中心为原点，车头向前为正。底盘后沿至车头（−1.05 至 +2.95 m）保持 2.10 m 全宽，尾段（−2.55 至 −1.05 m）居中宽 0.80 m。扒粮口前后长度待测，雷达至前沿 0.50 m 不用于推算扒粮口长度。旧的四点迁移脚本不适用于这版。核对各工作姿态、附件和点云自滤，确认尾部空缺处的真实障碍仍能被探测。两个障碍层要关闭按凸多边形清空车体范围的功能。

更新 Java 后加载地图，确认同时生成全局和局部八点轮廓、精停行为树 navigate_to_pose_precise.xml、双到位检查器以及新轨迹库。重建覆盖包并重启 Nav2，检查下方第 4 步。若现场明确配置了不同的完整规划时长，给校验脚本传入与 YAML 一致的 --planning-time 秒数。控制器仅加载普通检查器或仍在使用临时规划时长时先处理配置差异。后方探测未经验证时自动倒车脱困默认禁用。急停链路、通信时延和制动未验证前保持驱动隔离。

本次已分别更新 update_nav.sh 和 update_nav_lio.sh 的内嵌代码。按原部署方式选用其中一种，后者的内置离线源码限 Humble 1.1.20。校验脚本[check_nav2_lattice.py](../src/test/python/check_nav2_lattice.py)需要单独同步，在新版 ROS 环境中运行。--live 读取参数，--probe 另会请求一条规划路径。前端旧版蓝色车体仍画矩形，应以两个 costmap 的八个顶点和后端扫掠结果核对实际保护区域。

## 手动启动 MID360 的主机

当前使用 source /home/lio_ws/install/setup.bash 和 LIDAR_TYPE=mid360 ros2 launch /home/ros/robot_full.launch.py 时，跳过下方 systemd 流程。停稳、禁止发车，先加载地图确认两个配置文件已生成，然后在原启动终端 Ctrl+C 停止旧导航，确认没有重复导航进程。用 root 在新终端执行下面的命令，每一步成功后再继续。

~~~bash
cd /home/ros
bash update_nav.sh --manual --check
bash update_nav.sh --manual
bash /var/lib/wgai-nav/launch-mid360.sh --check
bash /var/lib/wgai-nav/launch-mid360.sh
~~~

最后一条命令前台启动，后续每次使用该入口。只用原命令不会主动加载新覆盖包。手动模式不会修改原工作空间、启动项或地图文件，也不会自动重启。回退时先 Ctrl+C 停止新版，再在新终端按原命令启动。不要使用 systemd 模式的 --rollback。核对下方第 4、5 步和验收要求。

## systemd 托管主机发布顺序

1. 在仿真或隔离环境验证。停稳、禁止发车并确认无活动任务后，按原流程备份配置、部署新业务 JAR 和配套 JavaAI 页面。若已部署上一版扫掠诊断页面，本轮无新增前端改动。
2. 核对 AGV 参数中普通导航连续倒车上限、倒车转速、平移侧边余量和旋转余量。固定车位入库上限单独生效。重新加载地图，生成 /home/ros/nav2_params_fastlio.yaml 和 /home/ros/agv_state_lattice.json。地图原点、车体和半径以现场为准。
3. 使用本包 update_nav.sh 代替旧脚本，按联合手册先用 --check 预检。实际安装会构建 Smac 与 RPP，并切换和重启导航服务。仅在已确认设备、版本、备份和停机窗口后操作，失败时按手册回退。只更新 Java 不能使 Smac 搜索阶段检查新动作。
4. 确认启动日志出现 ManeuverLattice signed sweep v2 enabled。使用 python3 check_nav2_lattice.py --live 检查参数，核对 shift_margin_m、turn_margin_m、reverse_limit_m。普通导航在试算前同步已声明参数，旧插件或响应异常时 Java 仍会复核。新诊断包中对照 navigation-capture.json 的 context.geometry.javaReverseLimitM 与 lattice-runtime.json。倒车转速禁用时有效上限为零。
5. 只在静止、无任务时试算。以下命令只请求路径，但会更新 /plan。检查同一地图、坐标和底盘朝向后再使用。

~~~bash
python3 check_nav2_lattice.py --probe 0.66 -0.84 -92.4 -5.20 1.75 177.5
~~~

## 验收

- 先在仿真验证同处不同方向小角度旋转、途中扫角碰撞、横移末端余量、未知格与越界。自动动作按实际角度检查，手动、固定示教和整圈演示保持原保护。
- 核对普通路线累计倒车预算，横移和旋转不重置。明确无法生成可执行的自动路线时，普通导航起步前允许 GridBased 试算。两条都不通过、定位无效或任务取消时不发车。动态障碍、点云覆盖不足和过期必须拦停。
- 本地通过独立 C++ 几何、Java 模拟、两帧离线地图及补丁生成测试。Linux ROS 2 完整构建、参数同步、定位、点云和底盘行为必须在现场验证。禁止将离线候选轨迹直接下发给车辆。
