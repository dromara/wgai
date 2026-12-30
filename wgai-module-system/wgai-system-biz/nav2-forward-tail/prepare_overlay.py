"""Create a separate Humble Smac + RPP overlay. Never modify the supplied package."""
import argparse
from pathlib import Path
import re
import shutil
import xml.etree.ElementTree as ET

SMAC = "nav2_smac_planner"
PACKAGE = "nav2_regulated_pure_pursuit_controller"
NAME = "regulated_pure_pursuit_controller"


def once(source, old, new):
    if source.count(old) != 1:
        raise ValueError("Unsupported Nav2 source or already patched: " + old)
    return source.replace(old, new)


def patch_smac(source):
    if ET.parse(source / "package.xml").findtext("name") != SMAC:
        raise ValueError("Expected sibling package " + SMAC)
    impl = (source / "src/smac_planner_hybrid.cpp").read_text(encoding="utf-8")
    if "wgai::" in impl or impl.count("_a_star->setStart(") != 1:
        raise ValueError("Unexpected or patched Smac source")
    impl = impl.replace("#include", '#include "global_departure.hpp"\n#include', 1)
    start_call = '  _a_star->setStart(mx_start, my_start, start_orientation_bin_int);'
    tag_call = '  _a_star->setStart(mx, my, static_cast<unsigned int>(orientation_bin));'
    tagged = tag_call in impl
    if tagged:
        impl = once(impl,tag_call,'''  unsigned int mx_start = mx, my_start = my;
  const auto start_orientation_bin_int = static_cast<unsigned int>(orientation_bin);
''' + start_call)
    impl = once(impl, start_call, '''  wgai::Departure departure;
  const double initial_yaw = tf2::getYaw(start.pose.orientation);
  const bool tail_start = _collision_checker.inCollision(
    static_cast<float>(mx_start), static_cast<float>(my_start),
    static_cast<float>(start_orientation_bin_int), _allow_unknown);
  if (tail_start) {
    if (_costmap_downsampler || _costmap_ros->getUseRadius() ||
      !wgai::findDeparture(
        *costmap, _costmap_ros->getRobotFootprint(),
        start.pose.position.x, start.pose.position.y, initial_yaw,
        goal.pose.position.x, goal.pose.position.y,
        start_orientation_bin_int, _angle_bin_size, _collision_checker, departure))
    {
      RCLCPP_WARN(_logger, "Starting point in lethal space: no verified forward departure");
      return nav_msgs::msg::Path{};
    }
    mx_start = departure.mx;
    my_start = departure.my;
  }
  _a_star->setStart(mx_start, my_start, start_orientation_bin_int);''')
    if not tagged:
        impl = once(impl, '    pose.pose = start.pose;', '''    if (tail_start) {return plan;}
    pose.pose = start.pose;''')
    anchor = '  // Publish raw path for debug\n  if (_raw_plan_publisher'
    impl = once(impl, anchor, '''  if (tail_start) {
    if (!wgai::prependDeparture(plan, start, departure, initial_yaw, costmap->getResolution())) {
      RCLCPP_WARN(_logger, "Rejected disconnected or reversing departure");
      plan.poses.clear();
      return plan;
    }
    RCLCPP_INFO(_logger, "Verified forward tail departure to (%.3f, %.3f)",
      departure.x, departure.y);
  }

''' + anchor)
    return once(impl, 'if (_smoother && num_iterations > 1)',
                'if (!tail_start && _smoother && num_iterations > 1)')


def patch_lattice(source):
    node = (source / "src/node_lattice.cpp").read_text(encoding="utf-8")
    plugin = (source / "src/smac_planner_lattice.cpp").read_text(encoding="utf-8")
    if 'lattice_sweep.hpp' in node + plugin:
        raise ValueError("Smac lattice already patched")
    node = once(node, "namespace nav2_smac_planner\n{", '''#include "lattice_sweep.hpp"
const wgai::LatticeSweep * & wgai::activeSweep()
{
  static thread_local const wgai::LatticeSweep * current = nullptr;
  return current;
}

namespace nav2_smac_planner
{''')
    # Projected heading is already corrected for reverse primitives.
    anchor = "    index = NodeLattice::getIndex("
    loop = "    const MotionPose & end_pose = motion_primitives[i]->poses.back();"
    node = once(node, loop, '''    const auto * sweep = wgai::activeSweep();
''' + loop)
    node = once(node, anchor, '''    if (sweep) {
      const double travel = wgai::LatticeSweep::travel(
        motion_table.getAngleFromBin(this->pose.theta), end_pose._x, end_pose._y,
        motion_primitives[i]->trajectory_length);
      if (travel < 0.) {
        double reverse = -travel;
        // A sideways motion or a spin does not reset the PLC odometry limit.
        NodePtr cursor = this;
        while (cursor->parent && sweep->allowsReverse(reverse)) {
          auto * prior = cursor->getMotionPrimitive();
          if (!prior) {break;}
          const auto & last = prior->poses.back();
          const double distance = wgai::LatticeSweep::travel(
            motion_table.getAngleFromBin(cursor->parent->pose.theta),
            last._x, last._y, prior->trajectory_length);
          if (distance > 0.) {break;}
          reverse -= distance;
          cursor = cursor->parent;
        }
        if (!sweep->allowsReverse(reverse)) {continue;}
      }
    }
    if (sweep && !sweep->valid(
        this->pose.x, this->pose.y, motion_table.getAngleFromBin(this->pose.theta),
        end_pose._x, end_pose._y, motion_table.getAngleFromBin(motion_projection.theta)))
    {
      continue;
    }

''' + anchor)
    plugin = plugin.replace("#include", '#include "lattice_sweep.hpp"\n#include <memory>\n#include', 1)
    plugin = once(plugin, "  _name = name;", '''  _name = name;
  if (name == "ManeuverLattice") {
    nav2_util::declare_parameter_if_not_declared(
      node, name + ".shift_margin_m", rclcpp::ParameterValue(0.30));
    nav2_util::declare_parameter_if_not_declared(
      node, name + ".turn_margin_m", rclcpp::ParameterValue(0.50));
    nav2_util::declare_parameter_if_not_declared(
      node, name + ".reverse_limit_m", rclcpp::ParameterValue(2.0));
    RCLCPP_INFO(_logger, "ManeuverLattice signed sweep v2 enabled");
  }''')
    # Read the parameter snapshot before taking planner locks, since a ROS
    # parameter callback takes them in parameter -> planner order.
    anchor = "  std::lock_guard<std::mutex> lock_reinit(_mutex);\n  steady_clock::time_point a = steady_clock::now();"
    plugin = once(plugin, anchor, '''  std::vector<rclcpp::Parameter> limits;
  if (_name == "ManeuverLattice") {
    auto owner = _node.lock();
    if (!owner) {throw std::runtime_error("Planner node unavailable");}
    limits = owner->get_parameters({
      _name + ".shift_margin_m", _name + ".turn_margin_m", _name + ".reverse_limit_m"});
    if (limits.size() != 3) {throw std::runtime_error("Missing sweep parameters");}
  }
''' + anchor)
    anchor = "  std::unique_lock<nav2_costmap_2d::Costmap2D::mutex_t> lock(*(_costmap->getMutex()));"
    plugin = once(plugin, anchor, anchor + '''
  std::unique_ptr<wgai::LatticeSweep> sweep;
  if (!limits.empty()) {
    sweep = std::make_unique<wgai::LatticeSweep>(
      *_costmap, _costmap_ros->getRobotFootprint(),
      limits[0].as_double(), limits[1].as_double(), limits[2].as_double());
  }
  wgai::SweepScope sweep_scope(sweep.get());''')
    return node, plugin


def prepare(source, workspace):
    if ET.parse(source / "package.xml").findtext("name") != PACKAGE:
        raise ValueError("Expected " + PACKAGE)
    if source == workspace or source in workspace.parents or workspace.exists():
        raise ValueError("Choose a new workspace outside the original package")
    cpp = Path("src", NAME + ".cpp")
    hpp = Path("include", PACKAGE, NAME + ".hpp")
    impl = (source / cpp).read_text(encoding="utf-8")
    decl = (source / hpp).read_text(encoding="utf-8")
    if "wgai::prediction" in impl or impl.count("inCollision(") != 3:
        raise ValueError("Unexpected collision check layout")
    # External callers without a signed velocity retain the full footprint.
    signature = r"inCollision\(\s*" + r",\s*".join(
        r"const double\s*&\s*" + arg for arg in ("x", "y", "theta")) + r"\)"
    for text in (decl, impl):
        if len(re.findall(signature, text)) != 1:
            raise ValueError("Unsupported inCollision signature")
    old = re.search(signature, decl).group()
    extra = old[:-1] + ", double projected_vx)"
    decl = once(decl, old + ";", old + ";\n  bool " + extra + ";")
    old = re.search(signature, impl).group()
    impl = once(impl, old, old + "\n{\n  return inCollision(x, y, theta, 0.0);\n}\n\n"
                "bool RegulatedPurePursuitController::" + extra)
    # RPP checks the current pose before producing its first motor command.
    current = re.findall(
        r"inCollision\(\s*robot_pose\.pose\.position\.x,\s*robot_pose\.pose\.position\.y,"
        r"\s*tf2::getYaw\(robot_pose\.pose\.orientation\)\s*\)", impl)
    if len(current) != 1:
        raise ValueError("Unsupported RPP current pose check")
    impl = once(impl, current[0], current[0][:-1] + ", linear_vel)")
    future = "inCollision(curr_pose.x, curr_pose.y, curr_pose.theta)"
    impl = once(impl, future, future[:-1] + ", linear_vel)")
    footprint = "costmap_ros_->getRobotFootprint()"
    impl = once(impl, "x, y, theta, " + footprint,
                "x, y, theta, wgai::prediction(" + footprint + ", projected_vx)")
    impl = impl.replace("#include", '#include "forward_tail.hpp"\n#include', 1)
    planner = source.parent / SMAC
    if planner == workspace or planner in workspace.parents:
        raise ValueError("Workspace must be outside both packages")
    if ET.parse(source / "package.xml").findtext("version") != ET.parse(planner / "package.xml").findtext("version"):
        raise ValueError("Smac and RPP versions differ")
    smac_impl = patch_smac(planner)
    node, plugin = patch_lattice(planner)
    dest = workspace / "src" / PACKAGE
    workspace.mkdir(parents=True)
    smac_dest = workspace / "src" / SMAC
    shutil.copytree(planner, smac_dest)
    for name in ("forward_tail.hpp", "global_departure.hpp", "lattice_sweep.hpp"):
        shutil.copyfile(Path(__file__).with_name(name), smac_dest / "src" / name)
    (smac_dest / "src/smac_planner_hybrid.cpp").write_text(smac_impl, encoding="utf-8")
    (smac_dest / "src/node_lattice.cpp").write_text(node, encoding="utf-8")
    (smac_dest / "src/smac_planner_lattice.cpp").write_text(plugin, encoding="utf-8")
    shutil.copytree(source, dest)
    shutil.copyfile(Path(__file__).with_name("forward_tail.hpp"), dest / cpp.parent / "forward_tail.hpp")
    (dest / cpp).write_text(impl, encoding="utf-8")
    (dest / hpp).write_text(decl, encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path)
    parser.add_argument("workspace", type=Path)
    args = parser.parse_args()
    prepare(args.package.resolve(), args.workspace.resolve())
