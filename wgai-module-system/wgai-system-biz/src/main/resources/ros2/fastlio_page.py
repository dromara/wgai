"""Read-only ROS 2 Humble probe for Livox CustomMsg -> FAST-LIO latency."""
import bisect
import json
import math
from pathlib import Path
import sys
import select
import os
import statistics
import struct
import time


def parse_livox(data):
    # XCDR1 alignment starts immediately after the four-byte encapsulation.
    if data[:2] not in (b'\x00\x01', b'\x00\x00'):
        raise ValueError("Unsupported CDR representation")
    endian = '<' if data[1] else '>'
    sec, ns, frame_size = struct.unpack_from(endian + 'iII', data, 4)
    pos = 4 + ((12 + frame_size + 7) // 8) * 8
    base, count, size = struct.unpack_from(endian + 'QI4xI', data, pos)
    if not size or count != size or not base:
        raise ValueError("Missing timebase or inconsistent point count")
    # CustomPoint is 19 bytes plus alignment before the next offset_time.
    last = pos + 20 + (size - 1) * 20
    if not 19 <= len(data) - last <= 22:
        raise ValueError("Unexpected CustomPoint layout")
    offset = struct.unpack_from(endian + 'I', data, last)[0]
    return sec * 10**9 + ns, base + offset


def summary(values):
    if not values:
        return None
    values = sorted(values)
    return dict(count=len(values), median_ms=round(statistics.median(values), 3),
                p95_ms=round(values[math.ceil(len(values) * .95) - 1], 3))


def analyze(rows):
    result = {}
    for topic, samples in rows.items():
        result[topic + '_age'] = summary([(wall - stamp) / 1e6 for _, stamp, wall, _ in samples])
    raw = {header: mono for header, _, _, mono in rows['raw']}
    result['raw_to_filtered'] = summary([(mono - raw[h]) / 1e6 for h, _, _, mono in rows['filtered'] if h in raw])
    imu = sorted((stamp, mono) for _, stamp, _, mono in rows['imu'])
    odom = sorted((stamp, mono) for _, stamp, _, mono in rows['odom'])
    pairs = []
    for _, end, _, received in rows['filtered']:
        index = bisect.bisect_left(odom, (end,))
        near = odom[max(0, index - 1):index + 1]
        if not near:
            continue
        stamp, published = min(near, key=lambda row: abs(row[0] - end))
        if abs(stamp - end) > 2_000_000:
            continue
        pair = dict(end_ns=str(end), odomStampNs=str(stamp), stamp_error_us=(stamp - end) / 1000,
                    filtered_to_odom_ms=(published - received) / 1e6)
        i = bisect.bisect_left(imu, (stamp,))
        if i < len(imu) and imu[i][0] - stamp <= 20_000_000:
            pair['imu_after_filtered_ms'] = (imu[i][1] - received) / 1e6
            pair['both_ready_to_odom_ms'] = (published - max(received, imu[i][1])) / 1e6
        pairs.append(pair)
    for key in ('filtered_to_odom_ms', 'imu_after_filtered_ms', 'both_ready_to_odom_ms'):
        result[key] = summary([p[key] for p in pairs if key in p])
    return result, pairs


class LatticeRecorder:
    """Optional, read-only. Keep at most two full costmaps in memory, encode after capture."""
    def __init__(self, node):
        from rcl_interfaces.srv import GetParameters
        self.names = ['ManeuverLattice.' + key for key in (
            'plugin', 'lattice_filepath', 'allow_reverse_expansion', 'allow_unknown',
            'smooth_path', 'rotation_penalty', 'reverse_penalty', 'change_penalty',
            'non_straight_penalty', 'analytic_expansion_max_length', 'analytic_expansion_ratio',
            'max_planning_time', 'max_iterations', 'lookup_table_size', 'tolerance',
            'shift_margin_m', 'turn_margin_m', 'reverse_limit_m')]
        self.request = GetParameters.Request(names=self.names)
        self.client = node.create_client(GetParameters, '/planner_server/get_parameters')
        self.future = None
        self.info = {'topic': '/global_costmap/costmap_raw', 'frames': 0}
        self.first = self.last = None
        try:
            from nav2_msgs.msg import Costmap
            from rclpy.qos import QoSProfile, ReliabilityPolicy
            node.create_subscription(Costmap, self.info['topic'], self.costmap,
                                     QoSProfile(depth=1, reliability=ReliabilityPolicy.BEST_EFFORT))
        except Exception as exc:
            self.info['subscriptionError'] = type(exc).__name__

    def costmap(self, msg):
        md = msg.metadata
        if not 0 < len(msg.data) == md.size_x * md.size_y <= 8000000:
            self.info['invalidOrLargeMap'] = len(msg.data)
            return
        self.info['frames'] += 1
        self.last = (time.time_ns(), msg)
        if self.first is None:
            self.first = self.last

    def poll(self):
        if self.future is None and self.client.service_is_ready():
            self.future = self.client.call_async(self.request)

    def finish(self):
        import base64
        import zlib
        try:
            if self.future is not None and self.future.done():
                fields = {1:'bool_value', 2:'integer_value', 3:'double_value', 4:'string_value'}
                self.info['parameters'] = {k:getattr(v, fields[v.type]) if v.type in fields else None
                                           for k,v in zip(self.names, self.future.result().values)}
            else:
                self.info['parameterError'] = 'no response'
        except Exception as exc:
            self.info['parameterError'] = type(exc).__name__
        if self.first is not None:
            with open('global-costmap.jsonl', 'wb') as out:
                for when,msg in ([self.first] if self.first is self.last else [self.first,self.last]):
                    md = msg.metadata
                    p,q = md.origin.position,md.origin.orientation
                    row = dict(receivedNs=str(when), frame=msg.header.frame_id,
                               stampNs=str(msg.header.stamp.sec*10**9+msg.header.stamp.nanosec),
                               width=md.size_x, height=md.size_y, resolution=md.resolution,
                               origin=[p.x,p.y,p.z,q.x,q.y,q.z,q.w],
                               uint8ZlibBase64=base64.b64encode(zlib.compress(bytes(msg.data),1)).decode())
                    line = (json.dumps(row,allow_nan=False)+'\n').encode()
                    if out.tell()+len(line) <= 8000000:
                        out.write(line)
                    else:
                        self.info['exportLimit'] = True
        Path('lattice-runtime.json').write_text(json.dumps(self.info,allow_nan=False,indent=2))


class LocalizationRecorder:
    """Read-only subscriptions. Keep source/arrival times, never apply TF to scan data."""
    def __init__(self, node):
        from rclpy.qos import QoSProfile, DurabilityPolicy, ReliabilityPolicy, qos_profile_sensor_data
        from tf2_msgs.msg import TFMessage
        from sensor_msgs.msg import LaserScan
        from geometry_msgs.msg import PoseWithCovarianceStamped
        from rcl_interfaces.srv import ListParameters, GetParameters
        self.requests = (ListParameters, GetParameters)
        self.clients = (node.create_client(ListParameters, '/amcl/list_parameters'),
                        node.create_client(GetParameters, '/amcl/get_parameters'))
        self.future = self.names = self.params = None
        self.next_try = 0
        self.errors = set()
        self.edges = set()
        self.counts = dict(scan=0, tf=0, tf_static=0, amcl=0)
        static = QoSProfile(depth=20, durability=DurabilityPolicy.TRANSIENT_LOCAL,
                            reliability=ReliabilityPolicy.RELIABLE)
        node.create_subscription(TFMessage, '/tf', lambda m: self.transforms(m,'tf'),
                                 QoSProfile(depth=100, reliability=ReliabilityPolicy.BEST_EFFORT))
        node.create_subscription(TFMessage, '/tf_static', lambda m: self.transforms(m,'tf_static'), static)
        node.create_subscription(LaserScan, '/scan', self.scan, qos_profile_sensor_data)
        node.create_subscription(PoseWithCovarianceStamped, '/amcl_pose', self.pose, qos_profile_sensor_data)
        self.files = {name:open(name+'.jsonl','wb') for name in ('tf','scan','amcl-pose')}

    def poll(self):
        # Never wait for a parameter service on the ROS callback thread.
        if self.params is not None or time.monotonic() < self.next_try:
            return
        try:
            if self.future is None:
                idx = int(self.names is not None)
                if not self.clients[idx].service_is_ready():
                    self.next_try = time.monotonic()+.25
                    return
                req = self.requests[idx].Request()
                if idx:
                    req.names = self.names
                self.future = self.clients[idx].call_async(req)
            elif self.future.done():
                response = self.future.result()
                self.future = None
                if self.names is None:
                    self.names = list(response.result.names)
                    if not self.names or len(self.names)>512:
                        raise ValueError('unexpected parameter count')
                else:
                    fields = ('','bool_value','integer_value','double_value','string_value',
                              'byte_array_value','bool_array_value','integer_array_value',
                              'double_array_value','string_array_value')
                    values = {}
                    for name,v in zip(self.names,response.values):
                        value = getattr(v,fields[v.type]) if v.type else None
                        if v.type >= 5:
                            value = [x[0] if isinstance(x,bytes) else x for x in value]
                        values[name] = value
                    if not values.get('robot_model_type') or len(values)!=len(self.names):
                        raise ValueError('incomplete parameter response')
                    self.params = dict(node='/amcl', receivedNs=str(time.time_ns()), values=values)
        except Exception:
            self.names = self.future = None
            self.next_try = time.monotonic()+1

    def write(self, file, kind, header, **fields):
        out = self.files[file]
        stamp = header.stamp
        row = dict(topic='/'+('amcl_pose' if kind=='amcl' else kind), frame=header.frame_id,
                   stampNs=str(stamp.sec*10**9+stamp.nanosec), receivedNs=str(time.time_ns()), **fields)
        data = (json.dumps(row, separators=(',',':'), allow_nan=False)+'\n').encode()
        limit = {'scan':48000000,'tf':16000000,'amcl-pose':8000000}[file]
        if out.tell()+len(data)>limit:
            self.errors.add('limit_'+file)
            return
        out.write(data)
        self.counts[kind] += 1

    def transforms(self,msg,kind):
        for tf in msg.transforms:
            t,q = tf.transform.translation,tf.transform.rotation
            try:
                self.write('tf',kind,tf.header,child=tf.child_frame_id,xyz=[t.x,t.y,t.z],xyzw=[q.x,q.y,q.z,q.w])
                if len(self.edges)<512:
                    self.edges.add((tf.header.frame_id.strip('/'),tf.child_frame_id.strip('/')))
            except (OSError,ValueError):
                self.errors.add('invalid_tf')

    def pose(self,msg):
        p,q = msg.pose.pose.position,msg.pose.pose.orientation
        try:
            self.write('amcl-pose','amcl',msg.header,xyz=[p.x,p.y,p.z],xyzw=[q.x,q.y,q.z,q.w],
                       covariance=list(msg.pose.covariance))
        except (OSError,ValueError):
            self.errors.add('invalid_amcl')

    def scan(self,msg):
        import base64
        # Preserve every float32 beam including infinities, NaNs and invalid returns.
        try:
            if not 0<len(msg.ranges)<=16384:
                raise ValueError('beam count')
            self.write('scan','scan',msg.header,angleMin=msg.angle_min,angleMax=msg.angle_max,
                       angleIncrement=msg.angle_increment,timeIncrement=msg.time_increment,
                       scanTime=msg.scan_time,rangeMin=msg.range_min,rangeMax=msg.range_max,
                       beamCount=len(msg.ranges),
                       rangesFloat32LE=base64.b64encode(struct.pack('<%df'%len(msg.ranges),*msg.ranges)).decode())
        except (OSError,ValueError,struct.error):
            self.errors.add('invalid_scan')

    def finish(self):
        for out in self.files.values():
            out.close()
        if self.params is None:
            self.errors.add('missing_amcl_params')
        for kind in ('scan','tf','tf_static'):
            if not self.counts[kind]:
                self.errors.add('missing_'+kind)
        # Stationary AMCL may not publish any new pose during this window.
        for edge in [('map','camera_init'),('camera_init','body'),('body','base_link')]:
            if edge not in self.edges:
                self.errors.add('missing_'+'_'.join(edge))
        info = dict(parameters=self.params,counts=self.counts,edges=sorted(self.edges),
                    warnings=sorted(self.errors), scanEncoding='base64 little endian float32 ranges in metres')
        Path('amcl-runtime.json').write_text(json.dumps(info,allow_nan=False,indent=2))
        return sorted(self.errors)


def main():
    import rclpy
    from rclpy.qos import qos_profile_sensor_data
    from livox_ros_driver2.msg import CustomMsg
    from sensor_msgs.msg import Imu
    from nav_msgs.msg import Odometry

    rclpy.init()
    node = rclpy.create_node('fastlio_delay_probe')
    rows = {key: [] for key in ('raw', 'filtered', 'imu', 'odom')}
    errors = {}
    from std_msgs.msg import String
    from rcl_interfaces.msg import Log
    start_ns = time.time_ns()
    internal = open("fastlio-internal.txt", "w", buffering=1)
    counts = dict(stage=0, rx=0, fault=0, empty=0)
    seen = set()
    def record(message):
        key = message.split(" ", 1)[0].rstrip(":")
        name = {"LIO_STAGE":"stage", "LIO_RX":"rx", "LIO_STREAM_FAULT":"fault",
                "LIO_EMPTY_IMU":"empty", "LIO_MAP":"map"}.get(key)
        if name is None or len(message)>768 or internal.tell()>8000000:
            return
        counts[name] = counts.get(name,0)+1
        if name == "rx" and "fault=1" in message:
            counts["fault"] += 1
        print(time.time_ns(), message.replace("\n"," "), file=internal)
    def log(msg):
        if msg.name.endswith("laser_mapping") and msg.msg.startswith(("LIO_STREAM_FAULT","LIO_EMPTY_IMU")):
            record(msg.msg)
    node.create_subscription(String, "/fastlio/page_timing", lambda m: record(m.data), qos_profile_sensor_data)
    node.create_subscription(Log, "/rosout", log, qos_profile_sensor_data)

    def callback(key):
        def receive(message):
            mono, wall = time.monotonic_ns(), time.time_ns()
            if key in ('raw', 'filtered'):
                try:
                    header, stamp = parse_livox(message)
                except (ValueError, struct.error, IndexError) as exc:
                    errors[str(exc)] = errors.get(str(exc), 0) + 1
                    return
            else:
                t = message.header.stamp
                header = stamp = t.sec * 10**9 + t.nanosec
            if len(rows[key]) >= (120000 if key=="imu" else 5000):
                errors["limit_"+key] = 1
                return
            seen.add(key)
            rows[key].append((header, stamp, wall, mono))
        return receive

    for key, topic, kind in [('raw', '/livox/lidar', CustomMsg), ('filtered', '/livox/lidar_filtered', CustomMsg),
                             ('imu', '/livox/imu', Imu), ('odom', '/Odometry', Odometry)]:
        node.create_subscription(kind, topic, callback(key), qos_profile_sensor_data, raw=kind is CustomMsg)

    lattice = None
    try:
        lattice = LatticeRecorder(node)
    except Exception as exc:
        errors['lattice_init_'+type(exc).__name__] = 1
    localization = None
    try:
        localization = LocalizationRecorder(node)
    except Exception as exc:
        errors["localization_init_"+type(exc).__name__] = 1
    deadline = time.monotonic() + float(sys.argv[1])
    external = ready = False
    try:
        while time.monotonic() < deadline and rclpy.ok():
            if select.select([sys.stdin], [], [], 0)[0]:
                break
            rclpy.spin_once(node, timeout_sec=.05)
            if localization:
                localization.poll()
            if lattice and lattice.future is None:
                try:
                    lattice.poll()
                except Exception as exc:
                    lattice.info['parameterError'] = type(exc).__name__
            if not external and len(seen) == 4:
                Path("external").touch()
                external = True
            if external and not ready and counts["stage"]:
                Path("ready").touch()
                ready = True
    finally:
        end_ns = time.time_ns()
        internal.close()
        node.destroy_node()
        rclpy.shutdown()
    summary_data, pairs = analyze(rows)
    warnings = []
    if lattice:
        try:
            lattice.finish()
        except Exception as exc:
            errors['lattice_export_'+type(exc).__name__] = 1
    if localization:
        try:
            warnings.extend(localization.finish())
        except (OSError,ValueError):
            warnings.append("localization_export_failed")
    else:
        warnings.append("missing_localization")
    for name in rows:
        if not rows[name]:
            warnings.append("missing_"+name)
    if not counts["stage"] or not counts["rx"]:
        warnings.append("missing_internal")
    if not pairs:
        warnings.append("no_matched_frames")
    if counts["fault"]:
        warnings.append("stream_fault")
    if errors:
        warnings.append("parse_or_limit")
    with open("delay.tmp","w") as out:
        json.dump(dict(startNs=str(start_ns), endNs=str(end_ns), summary=summary_data,
                       pairs=pairs, errors=errors, counts=counts, warnings=warnings,
                       timeBasis="ROS scan end and Odometry header in ns. Durations use observer monotonic clock."),out)
    os.replace("delay.tmp","fastlio-delay.json")
    Path("status").write_text(",".join(warnings) or "ok")


if __name__ == "__main__":
    main()
