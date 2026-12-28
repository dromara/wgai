#pragma once
#include "forward_tail.hpp"
#include <algorithm>
#include <cmath>
#include <vector>

namespace wgai
{
// Only used on a rejected Hybrid-A* start. All coordinates are base_link in map metres.
struct Departure
{
  unsigned int mx = 0, my = 0;
  double straight = 0, x = 0, y = 0;
};

// Scan the *filled* swept polygon, including cell extent, not just its vertices.
// The two oblique sides run from the padded shoulder to the padded rear corners.
// A cell is rejected unless a separating axis proves it lies outside the sweep.
template<class Grid>
bool sweep(
  Grid & grid, double x, double y, double yaw, double pad, double length,
  bool tapered, double & tail_clearance)
{
  const double c = std::cos(yaw), s = std::sin(yaw);
  const double res = grid.getResolution(), half = res * 0.5;
  const double rear = -2.55 - pad, front = 2.95 + pad + length, width = 1.05 + pad;
  const double mid = (front + rear) * 0.5, span = (front - rear) * 0.5;
  const double dx = std::abs(c) * span + std::abs(s) * width;
  const double dy = std::abs(s) * span + std::abs(c) * width;
  unsigned int x0, y0, x1, y1;
  if (!grid.worldToMap(x + mid*c - dx - 1e-8, y + mid*s - dy - 1e-8, x0, y0) ||
    !grid.worldToMap(x + mid*c + dx + 1e-8, y + mid*s + dy + 1e-8, x1, y1))
  {
    return false;
  }
  const double extent = half * (std::abs(c) + std::abs(s)) + 1e-8;
  for (unsigned int j = y0; j <= y1; ++j) {
    for (unsigned int i = x0; i <= x1; ++i) {
      const auto cost = grid.getCost(i, j);
      if (cost < 253) {continue;}
      double wx, wy;
      grid.mapToWorld(i, j, wx, wy);
      const double u = c*(wx-x) + s*(wy-y), v = -s*(wx-x) + c*(wy-y);
      if (u + extent < rear || u - extent > front || std::abs(v) - extent > width) {
        continue;
      }
      // Inscribed inflation is a centre constraint, not a second footprint padding.
      if (cost == 253) {
        if (std::abs(v) <= extent && u >= -extent && u <= length + extent) {return false;}
        continue;
      }
      if (!tapered || cost == 255) {return false;}
      // In forward translation the widest section at each fixed world point
      // occurs at the start. Both sloping edges therefore stay at the start.
      const double slope = (u - rear) / 3.0;
      if (std::abs(v) - extent <= 0.55 + pad + slope + extent / 3.0) {return false;}
      tail_clearance = std::max(tail_clearance, u + extent - rear);
    }
  }
  return true;
}

template<class Grid, class Polygon, class Checker>
bool findDeparture(
  Grid & grid, const Polygon & body, double x, double y, double yaw,
  double gx, double gy, unsigned int bin, double bin_size,
  Checker & checker, Departure & out)
{
  const double res = grid.getResolution();
  if (!std::isfinite(yaw) || !std::isfinite(x) || !std::isfinite(y) ||
    !std::isfinite(gx) || !std::isfinite(gy) || !std::isfinite(bin_size) ||
    !(res >= 0.01 && res <= 0.10) || !(bin_size > 0 && bin_size <= 0.10) ||
    body.size() != 4 || prediction(body, 1.0).size() != 6)
  {
    return false;
  }
  const double pad = body[0].x - 2.95;
  if (pad > 0.30) {return false;}
  const double c = std::cos(yaw), s = std::sin(yaw);
  const double ahead = (gx-x)*c + (gy-y)*s;
  double clear = 0;
  // Require evidence of a lethal cell solely in an unused tail corner.
  if (ahead <= 0 || !sweep(grid, x, y, yaw, pad, 0, true, clear) || clear <= 0) {
    return false;
  }
  const double turn = std::abs(std::remainder(bin*bin_size - yaw, 2*std::acos(-1.0)));
  if (turn > bin_size * 0.5 + 1e-5) {return false;}
  // Include snapping to the map cell centre and the heading bin. The last
  // portion is checked with an expanded full rectangle, not the tapered hull.
  const double margin = res*std::sqrt(0.5) + std::hypot(2.95+pad, 1.05+pad)*turn;
  const double join = std::max(0.30, 6*res);
  out.straight = clear + margin + res;
  const double distance = out.straight + join;
  if (distance > 2.2 || distance + res > ahead ||
    !sweep(grid, x, y, yaw, pad, out.straight, true, clear) ||
    !sweep(grid, x + out.straight*c, y + out.straight*s, yaw, pad + margin, join, false, clear) ||
    !grid.worldToMap(x + distance*c, y + distance*s, out.mx, out.my) ||
    checker.inCollision(static_cast<float>(out.mx), static_cast<float>(out.my),
      static_cast<float>(bin), false))
  {
    return false;
  }
  grid.mapToWorld(out.mx, out.my, out.x, out.y);
  return true;
}

// Prepend only to a completed plan. Keep the exact start and the Smac join
// once each. No shortcut or smoothing across the verified departure.
template<class Path, class Pose>
bool prependDeparture(
  Path & plan, const Pose & start, const Departure & d, double yaw, double res)
{
  if (plan.poses.size() < 2) {return false;}
  const auto & p = plan.poses.front().pose.position;
  const auto & q = plan.poses[1].pose.position;
  const double c = std::cos(yaw), s = std::sin(yaw);
  if (!(std::hypot(p.x-d.x, p.y-d.y) < 1e-5) || !((q.x-p.x)*c + (q.y-p.y)*s > 0)) {
    return false;
  }
  Pose pose = start;
  pose.header = plan.header;
  const double x = start.pose.position.x, y = start.pose.position.y;
  const double ax = x + d.straight*c, ay = y + d.straight*s;
  std::vector<Pose> prefix;
  const int n = static_cast<int>(std::ceil(d.straight/res));
  const int k = static_cast<int>(std::ceil(std::hypot(d.x-ax, d.y-ay)/res));
  for (int i = 0; i < n+k; ++i) {
    const double t = i < n ? static_cast<double>(i)/n : static_cast<double>(i-n)/k;
    pose.pose.position.x = i < n ? x + (ax-x)*t : ax + (d.x-ax)*t;
    pose.pose.position.y = i < n ? y + (ay-y)*t : ay + (d.y-ay)*t;
    prefix.push_back(pose);
  }
  plan.poses.insert(plan.poses.begin(), prefix.begin(), prefix.end());
  return true;
}
}  // namespace wgai
