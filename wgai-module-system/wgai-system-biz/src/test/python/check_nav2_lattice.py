"""Check the AGV control set offline or probe an idle Nav2 planner. Never send drive goals."""
import argparse
import ast
import json
import math
from collections import Counter
from pathlib import Path

ID = 'ManeuverLattice'


def require(ok, message):
    if not ok:
        raise SystemExit('FAIL: ' + message)


def check_file(path):
    data = json.loads(Path(path).read_text(encoding='utf8'))
    md, moves = data['lattice_metadata'], data['primitives']
    angles = md['heading_angles']
    require(len(angles) == md['num_of_headings'] == 128 and
            len(moves) == md['number_of_trajectories'] == 1408, 'control set size')
    require(md['grid_resolution'] == .05 and md['turning_radius'] > 0, 'grid or radius')
    for i, move in enumerate(moves):
        require(move['start_angle_index'] == i // 11, 'heading order')
        x, y, yaw = move['poses'][-1]
        require(abs(yaw - angles[move['end_angle_index']]) < 1e-6 and
                all(abs(v * 20 - round(v * 20)) < 1e-6 for v in (x, y)), 'endpoint')
    # With allow_reverse_expansion the opposite heading contributes a second
    # set of displacements. Check both lateral directions at every axis.
    for h in (0, 32, 64, 96):
        edges = set()
        for move in moves:
            if move['start_angle_index'] not in (h, (h+64)%128):
                continue
            x,y,_ = move['poses'][-1]
            turn = (move['end_angle_index'] - move['start_angle_index']) % 128
            if abs(x)+abs(y)<1e-7:
                edges.add(('spin', turn))
            elif turn == 0 and abs(x*math.cos(angles[h])+y*math.sin(angles[h]))<1e-7:
                edges.add(('shift', round((-x*math.sin(angles[h])+y*math.cos(angles[h]))/.05)))
        require({('spin',1),('spin',127)} <= edges, 'missing spin at '+str(h))
        require(all(('shift',n) in edges for n in (-4,-3,3,4)), 'old or missing shifts at '+str(h))
    print('OK control set', path, 'R(m)', md['turning_radius'])
    return md['turning_radius']


def check_footprint(name, raw):
    # base_link is the steering centre. Compare every vertex, including the two shoulders.
    expected = [[2.95,-1.05],[2.95,1.05],[-1.05,1.05],[-1.05,.40],
                [-2.55,.40],[-2.55,-.40],[-1.05,-.40],[-1.05,-1.05]]
    try:
        points = ast.literal_eval(raw)
        ok = len(points) == len(expected) and all(len(p) == 2 and
            all(math.isclose(x, y, rel_tol=0, abs_tol=1e-6) for x,y in zip(p,q))
            for p,q in zip(points,expected))
    except (SyntaxError,ValueError,TypeError):
        ok = False
    require(ok, name+' needs the 8-point base_link footprint (front width 2.10 m, tail 0.80 m)')
    return points


def live(args):
    import rclpy
    from rcl_interfaces.srv import GetParameters
    from nav2_msgs.action import ComputePathToPose
    from rclpy.action import ActionClient
    rclpy.init(args=[])
    node = rclpy.create_node('check_agv_lattice')

    def wait(future):
        rclpy.spin_until_future_complete(node, future, timeout_sec=60)
        require(future.done(), 'ROS response timeout')
        return future.result()

    def params(name, names):
        client = node.create_client(GetParameters, name + '/get_parameters')
        require(client.wait_for_service(timeout_sec=8), name + ' unavailable')
        result = wait(client.call_async(GetParameters.Request(names=names)))
        require(result is not None and len(result.values) == len(names),
                name+' missing parameters: '+', '.join(names))
        return result.values

    try:
        plugins, plugin, file, reverse, smooth, unknown = params('/planner_server',
            ['planner_plugins'] + [ID + '.' + k for k in (
                'plugin', 'lattice_filepath', 'allow_reverse_expansion', 'smooth_path', 'allow_unknown')])
        require(ID in plugins.string_array_value and
                plugin.string_value == 'nav2_smac_planner/SmacPlannerLattice', 'planner plugin')
        require(reverse.bool_value and smooth.type == unknown.type == 1 and
                not smooth.bool_value and not unknown.bool_value, 'planner flags')
        radius = check_file(file.string_value)
        shift, turn, limit = params('/planner_server', [ID+'.shift_margin_m',ID+'.turn_margin_m',ID+'.reverse_limit_m'])
        require(shift.type == turn.type == limit.type == 3 and min(shift.double_value,turn.double_value,limit.double_value)>=0,
                'missing ManeuverLattice sweep parameters, check Smac overlay and YAML')
        print('Sweep shift/turn margins and reverse limit (m)', shift.double_value, turn.double_value, limit.double_value)
        connector, spin, budget = params('/planner_server', [
            ID+'.analytic_expansion_max_length',ID+'.rotation_penalty',ID+'.max_planning_time'])
        print('Runtime connector(m), spin cost, time(s)', connector.double_value, spin.double_value, budget.double_value)
        require(math.isclose(connector.double_value,.75*radius,rel_tol=1e-5)
                and math.isclose(spin.double_value,radius*math.tau/128/.05,rel_tol=1e-5),
                'stale lattice parameters, reload map and restart Nav2')
        require(budget.type == 3 and math.isclose(budget.double_value, args.planning_time),
                'planner budget differs from the deployment YAML, reload map and restart Nav2')
        for name in ('global_costmap','local_costmap'):
            res, body, pad, clear, frame = params('/'+name+'/'+name,
                ['resolution','footprint','footprint_padding','obstacle_layer.footprint_clearing_enabled',
                 'robot_base_frame'])
            require(name != 'global_costmap' or abs(res.double_value - .05) < 1e-7, 'global resolution')
            require(frame.string_value == 'base_link' and pad.type == 3 and math.isfinite(pad.double_value) and pad.double_value >= 0,
                    name+' frame or padding')
            require(clear.type == 1 and not clear.bool_value, name+' obstacle layer footprint clearing enabled')
            print(name, check_footprint(name,body.string_value), 'padding', pad.double_value)
        plugins, = params('/controller_server', ['goal_checker_plugins'])
        require({'general_goal_checker', 'approach_goal_checker'} <= set(plugins.string_array_value),
                'precise parking requires both goal checkers, loaded: '+str(list(plugins.string_array_value)))
        tolerance, = params('/controller_server', ['approach_goal_checker.xy_goal_tolerance'])
        require(tolerance.type == 3 and 0 < tolerance.double_value <= .08,
                'precise parking requires approach_goal_checker <= 0.08 m')
        print('Goal checkers', list(plugins.string_array_value), 'approach tolerance', tolerance.double_value)
        if not args.probe:
            return
        action = ActionClient(node, ComputePathToPose, '/compute_path_to_pose')
        require(action.wait_for_server(timeout_sec=8), 'planner action unavailable')
        goal = ComputePathToPose.Goal()
        goal.planner_id, goal.use_start = ID, True
        for msg, (x, y, deg) in zip((goal.start, goal.goal), (args.probe[:3], args.probe[3:])):
            msg.header.frame_id = 'map'
            msg.pose.position.x, msg.pose.position.y = x, y
            msg.pose.orientation.z = math.sin(math.radians(deg) / 2)
            msg.pose.orientation.w = math.cos(math.radians(deg) / 2)
        handle = wait(action.send_goal_async(goal))
        require(handle.accepted, 'planner rejected probe')
        result = wait(handle.get_result_async())
        require(result.status == 4 and len(result.result.path.poses) >= 2, 'no usable path')
        path = result.result.path.poses
        counts = Counter()
        for a, b in zip(path, path[1:]):
            p, q = a.pose, b.pose
            dx, dy = q.position.x - p.position.x, q.position.y - p.position.y
            yaw = 2 * math.atan2(p.orientation.z, p.orientation.w)
            along = dx * math.cos(yaw) + dy * math.sin(yaw)
            if math.hypot(dx, dy) < .0001:
                angle = 2 * math.atan2(q.orientation.z, q.orientation.w) - yaw
                if abs(math.remainder(angle, 2 * math.pi)) > .0001:
                    counts['spin'] += 1
            elif abs(along) < .0001:
                counts['shift'] += 1
            elif abs(along) >= .98 * math.hypot(dx, dy):
                counts['forward' if along > 0 else 'reverse'] += 1
            else:
                raise SystemExit('FAIL: diagonal motion')
        require(counts, 'empty motion')
        print('OK path sample counts', dict(counts))
    finally:
        node.destroy_node()
        rclpy.shutdown()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--file', default='/home/ros/agv_state_lattice.json')
    parser.add_argument('--planning-time', type=float, default=18.0, help='expected ManeuverLattice duration in YAML (s)')
    parser.add_argument('--live', action='store_true', help='read ROS parameters on the Nav2 host')
    parser.add_argument('--probe', type=float, nargs=6, metavar=('SX', 'SY', 'SYAW', 'GX', 'GY', 'GYAW'),
                        help='idle only, updates /plan. Map base_link, metres and degrees. Implies --live')
    args = parser.parse_args()
    if args.live or args.probe:
        live(args)
    else:
        check_file(args.file)
