#include "forward_tail.hpp"
#include <cassert>
#include <vector>

struct Point {double x, y;};
using Body = std::vector<Point>;

int main()
{
  for (double pad : {0.0, 0.01, 0.15}) {
    const double front = 2.95 + pad, back = -2.55 - pad, w = 1.05 + pad;
    Body rect{{front, -w}, {front, w}, {back, w}, {back, -w}};
    for (double vx : {0.0, -0.25, std::nan("")}) {
      const auto current = wgai::prediction(rect, vx);
      assert(current.size() == 4 && current[2].y == w && current[3].x == back);
    }
    const auto p = wgai::prediction(rect, 0.01);
    assert(p.size() == 6 && p[0].x == front && p[1].y == w);
    assert(std::abs(p[2].x + w) < 1e-6 && p[2].y == w && p[5].y == -w);
    assert(p[3].x == back && p[4].x == back);
    assert(std::abs(p[3].y - 0.55 - pad) < 1e-6 && p[4].y == -p[3].y);
    rect[3].x -= 0.1;
    assert(wgai::prediction(rect, 0.1).size() == 4);
    rect.pop_back();
    assert(wgai::prediction(rect, 0.1).size() == 3);
  }
}
