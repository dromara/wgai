#include "global_departure.hpp"
#include <cassert>
#include <iostream>

struct Point {double x, y;};
struct Pose {int header; struct {Point position;} pose;};
struct Path {int header; std::vector<Pose> poses;};
struct Checker {
  bool blocked = false;
  bool inCollision(const float &, const float &, const float &, const bool & unknown) {
    assert(!unknown);
    return blocked;
  }
};

struct Grid {
  std::vector<unsigned char> cells = std::vector<unsigned char>(400*400);
  double getResolution() const {return 0.05;}
  bool worldToMap(double x, double y, unsigned & i, unsigned & j) const {
    if (x < -10 || y < -10 || x >= 10 || y >= 10) {return false;}
    i = static_cast<unsigned>((x+10)*20);
    j = static_cast<unsigned>((y+10)*20);
    return true;
  }
  void mapToWorld(unsigned i, unsigned j, double & x, double & y) const {
    x = (i+0.5)*0.05-10;
    y = (j+0.5)*0.05-10;
  }
  unsigned char getCost(unsigned i, unsigned j) const {return cells.at(i+400*j);}
  void put(double x, double y, unsigned char value = 254) {
    unsigned i, j;
    assert(worldToMap(x,y,i,j));
    cells.at(i+400*j) = value;
  }
};

int main() {
  const double step = std::acos(-1.0)/36;
  for (double pad : {0., 0.15}) {
    const double front = 2.95+pad, rear = -2.55-pad, w = 1.05+pad;
    const std::vector<Point> body{{front,-w},{front,w},{rear,w},{rear,-w}};
    for (int bin=0; bin<72; ++bin) {
      for (double sign : {-1.,1.}) {
        const double yaw = std::remainder(bin*step+sign*.037, 2*std::acos(-1.0));
        const double c = std::cos(yaw), s = std::sin(yaw);
        Grid grid;
        Checker checker;
        wgai::Departure d;
        auto put = [&](double x,double y,unsigned char cost) {
          grid.put(x*c-y*s,x*s+y*c,cost);
        };
        auto allowed = [&](double distance) {
          return wgai::findDeparture(grid,body,0,0,yaw,distance*c,distance*s,bin,step,checker,d);
        };
        assert(!allowed(6));  // no evidence for overriding a rejected start
        put(rear+.15,sign*(w-.06),254);
        const auto original = grid.cells;
        assert(allowed(6) && d.straight > .15 && d.straight < 1.);
        assert(grid.cells == original);
        Path path{12,{{12,{{d.x,d.y}}},{12,{{d.x+.1*c,d.y+.1*s}}}}};
        Pose start{5,{{0,0}}};
        Path reverse = path;
        reverse.poses.back().pose.position = {d.x-.1*c,d.y-.1*s};
        assert(!wgai::prependDeparture(reverse,start,d,yaw,.05));
        Path empty{12,{}};
        assert(!wgai::prependDeparture(empty,start,d,yaw,.05));
        assert(wgai::prependDeparture(path,start,d,yaw,.05));
        assert(path.poses.front().pose.position.x == 0 && path.poses.front().header == 12);
        for (size_t i=1; i+1<path.poses.size(); ++i) {
          const auto & a = path.poses[i-1].pose.position;
          const auto & b = path.poses[i].pose.position;
          assert((b.x-a.x)*c+(b.y-a.y)*s > 0 && std::hypot(a.x-b.x,a.y-b.y) < .050001);
        }
        assert(!allowed(-6) && !allowed(.1));
        checker.blocked = true;
        assert(!allowed(6));
        checker.blocked = false;
        for (Point obstacle : std::vector<Point>{{rear+.1,0},{rear+.15,sign*(.55+pad)},
          {0,0},{-1,sign*(w-.05)},{front+.1,0},{front+.5,0}}) {
          grid.cells = original;
          put(obstacle.x,obstacle.y,254);
          assert(!allowed(6));
        }
        grid.cells = original;
        put(front+.1,0,255);
        assert(!allowed(6));
        grid.cells = original;
        put(.15,0,253);
        assert(!allowed(6));
        grid.cells = original;
        auto wrong = body;
        wrong[1].x += .2;
        assert(!wgai::findDeparture(grid,wrong,0,0,yaw,6*c,6*s,bin,step,checker,d));
        assert(!wgai::findDeparture(grid,body,9,9,yaw,9+6*c,9+6*s,bin,step,checker,d));
      }
    }
  }
  std::cout << "PASS 288 forward departures, swept obstacles, join, reverse and failure cases\n";
  return 0;
}
