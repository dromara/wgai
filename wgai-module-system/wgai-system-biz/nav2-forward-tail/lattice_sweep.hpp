#pragma once
#include <algorithm>
#include <cmath>
#include <stdexcept>
#include <vector>

namespace wgai
{
// A per-plan index of lethal and unknown cells. Coordinates refer to cell
// centres (as in Smac). The costmap is locked by createPlan during construction.
class LatticeSweep
{
  double res_, front_, rear_, half_, shift_, turn_, reverse_;
  int width_, height_;
  std::vector<std::vector<int>> rows_;

  bool clear(double x, double y, double yaw, double low, double high, double extra) const
  {
    const double c = std::cos(yaw), s = std::sin(yaw);
    const double u = (front_ - rear_) / (2 * res_);
    const double v = (high + low) / (2 * res_);
    x += c * u - s * v;
    y += s * u + c * v;
    const double a = ((front_ + rear_) * .5 + extra) / res_;
    const double b = ((high - low) * .5 + extra) / res_;
    // SAT for an oriented rectangle and closed grid squares, including contact.
    const double dx = std::abs(c)*a + std::abs(s)*b + .50001;
    const double dy = std::abs(s)*a + std::abs(c)*b + .50001;
    if (x-dx <= -1 || y-dy <= -1 || x+dx >= width_ || y+dy >= height_) {return false;}
    const int left = static_cast<int>(std::ceil(x-dx));
    const int last = static_cast<int>(std::floor(y+dy));
    const double h = .5*(std::abs(c)+std::abs(s)) + .00001;
    for (int j = static_cast<int>(std::ceil(y-dy)); j <= last; ++j) {
      const auto & row = rows_[j];
      if (row.empty() || row.back()<left || row.front()>x+dx) {continue;}
      auto it = std::lower_bound(row.begin(),row.end(),left);
      for (; it!=row.end() && *it<=x+dx; ++it) {
        if (std::abs((*it-x)*c+(j-y)*s)<=a+h &&
          std::abs((j-y)*c-(*it-x)*s)<=b+h) {return false;}
      }
    }
    return true;
  }

public:
  template<class Map, class Polygon>
  LatticeSweep(const Map & map, const Polygon & footprint, double shift, double turn, double reverse=2.)
  : res_(map.getResolution()), front_(0), rear_(0), half_(0), shift_(shift), turn_(turn),
    reverse_(reverse), width_(map.getSizeInCellsX()), height_(map.getSizeInCellsY())
  {
    for (const auto & p : footprint) {
      front_=std::max(front_,double(p.x));
      rear_=std::max(rear_,-double(p.x));
      half_=std::max(half_,std::abs(double(p.y)));
    }
    if (!(std::abs(res_-.05)<1e-6 && width_>0 && height_>0 &&
      front_>=2.94999 && rear_>=2.54999 && half_>=1.04999 &&
      std::isfinite(front_+rear_+half_+shift+turn+reverse) && shift>=0 && turn>=0 && reverse>=0))
    {
      throw std::runtime_error("ManeuverLattice invalid sweep configuration");
    }
    // Padded Nav2 footprint already contains global padding.
    turn_=std::max(0.,turn-std::min({front_-2.95,rear_-2.55,half_-1.05}));
    rows_.resize(height_);
    const auto * data=map.getCharMap();
    for (int j=0; j<height_; ++j) {
      for (int i=0; i<width_; ++i) {
        if (data[j*width_+i]>=254) {rows_[j].push_back(i);}
      }
    }
  }

  // Positive travel resets the reverse budget. Shifts and spins do not.
  static double travel(double yaw, double dx, double dy, double length)
  {
    const double along=dx*std::cos(yaw)+dy*std::sin(yaw);
    return std::abs(along)<1e-4 ? 0. : std::copysign(std::max(length,std::hypot(dx,dy)),along);
  }
  bool allowsReverse(double metres) const {return metres<=reverse_+1e-7;}

  bool valid(double x, double y, double yaw, double dx, double dy, double end) const
  {
    if (!std::isfinite(x+y+yaw+dx+dy+end)) {return false;}
    const double delta=std::atan2(std::sin(end-yaw),std::cos(end-yaw));
    if (std::hypot(dx,dy)<1e-4) {
      const int n=std::max(1,int(std::ceil(std::abs(delta)*180/3.141592653589793)));
      const double radius=std::hypot(std::max(front_,rear_)+turn_,half_+turn_);
      const double extra=turn_+2*radius*std::sin(std::abs(delta)/(4*n));
      for (int i=0; i<n; ++i) {
        if (!clear(x,y,yaw+delta*(i+.5)/n,-half_,half_,extra)) {return false;}
      }
    } else if (std::abs(delta)<1e-4 && std::abs(dx*std::cos(yaw)+dy*std::sin(yaw))<1e-4) {
      const double lateral=dy*std::cos(yaw)-dx*std::sin(yaw);
      const double travel=lateral+std::copysign(shift_,lateral);
      return clear(x,y,yaw,-half_+std::min(0.,travel),half_+std::max(0.,travel),0.);
    }
    return true;  // Original Smac checks still apply to every motion.
  }
};

// One definition in node_lattice.cpp, shared by the plugin and search library.
const LatticeSweep * & activeSweep();
struct SweepScope
{
  const LatticeSweep * previous;
  explicit SweepScope(const LatticeSweep * p) : previous(activeSweep()) {activeSweep()=p;}
  ~SweepScope() {activeSweep()=previous;}
};
}  // namespace wgai
