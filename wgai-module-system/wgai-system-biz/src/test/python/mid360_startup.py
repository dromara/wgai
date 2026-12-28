"""Read-only MID360 startup snapshot. Run in the same ROS environment as the launch."""
import os
import time
import subprocess
from collections import Counter


def stats(rows):
    if not rows:
        return 'NO DATA'
    stamps = [s for _, s in rows]
    rate = (len(rows)-1) / max(1e-9, rows[-1][0]-rows[0][0])
    return ('n=%d rate=%.1f Hz stamp=%.6f -> %.6f repeated=%d backwards=%d' %
            (len(rows), rate, stamps[0]/1e9, stamps[-1]/1e9,
             sum(a == b for a,b in zip(stamps,stamps[1:])),
             sum(a > b for a,b in zip(stamps,stamps[1:]))))


def main():
    import rclpy
    from rclpy.qos import qos_profile_sensor_data
    from sensor_msgs.msg import Imu
    from nav_msgs.msg import Odometry
    from livox_ros_driver2.msg import CustomMsg
    from tf2_ros import Buffer, TransformListener
    from rclpy.time import Time
    print('ROS_DOMAIN_ID', os.getenv('ROS_DOMAIN_ID','0'))
    for cmd in (['systemctl','is-active','robot-nav'], ['ros2','lifecycle','get','/planner_server'],
                ['ros2','lifecycle','get','/controller_server']):
        print(' '.join(cmd), flush=True)
        try:
            subprocess.run(cmd, timeout=5, check=False)
        except (OSError,subprocess.TimeoutExpired) as exc:
            print(exc)
    rclpy.init()
    node = rclpy.create_node('mid360_startup_snapshot')
    buf = Buffer()
    listener = TransformListener(buf, node)
    topics = {'/livox/imu':Imu, '/livox/lidar':CustomMsg, '/Odometry':Odometry}
    rows = {key:[] for key in topics}

    def cb(topic):
        def receive(msg):
            stamp = msg.header.stamp
            rows[topic].append((time.monotonic(), stamp.sec*1000000000 + stamp.nanosec))
        return receive

    try:
        for topic, kind in topics.items():
            node.create_subscription(kind,topic,cb(topic),qos_profile_sensor_data)
        end = time.monotonic()+8
        while time.monotonic()<end:
            rclpy.spin_once(node,timeout_sec=.1)
        print('duplicate nodes:', {k:v for k,v in Counter(node.get_node_names_and_namespaces()).items() if v>1})
        for topic, samples in rows.items():
            print(topic, stats(samples))
            for direction, endpoints in [('pub',node.get_publishers_info_by_topic(topic)),
                                         ('sub',node.get_subscriptions_info_by_topic(topic))]:
                for ep in endpoints:
                    if ep.node_name != node.get_name():
                        print(' ',direction,ep.node_namespace,ep.node_name,ep.qos_profile.reliability.name)
        imu, laser = rows['/livox/imu'], rows['/livox/lidar']
        if imu and laser:
            print('latest lidar minus IMU (s):', (laser[-1][1]-imu[-1][1])/1e9)
        for source in ('body','base_link'):
            print('camera_init <-',source,buf.can_transform('camera_init',source,Time()))
    finally:
        listener.unregister()
        node.destroy_node()
        rclpy.shutdown()


if __name__ == '__main__':
    main()
