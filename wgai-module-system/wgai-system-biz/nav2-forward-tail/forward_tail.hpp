#pragma once
#include <cmath>

namespace wgai
{
// Input is the live padded footprint, expressed in base_link.
template<class Polygon>
Polygon prediction(Polygon body, double vx)
{
  if (!std::isfinite(vx) || vx <= 0.0 || body.size() != 4) {
    return body;
  }
  const double pad = body[0].x - 2.95;
  if (!std::isfinite(pad) || pad < 0.0) {
    return body;
  }
  for (int i = 0; i < 4; ++i) {
    const auto & p = body[i];
    const double x = i < 2 ? 2.95 + pad : -2.55 - pad;
    const double y = (i == 0 || i == 3 ? -1 : 1) * (1.05 + pad);
    if (!std::isfinite(p.x) || !std::isfinite(p.y) ||
      std::abs(p.x - x) > 1e-6 || std::abs(p.y - y) > 1e-6)
    {
      return body;
    }
  }
  auto left = body[2];
  auto right = body[3];
  left.x = right.x = -1.05 - pad;
  // Retain 15 cm beyond the measured 40 cm half width, plus costmap padding.
  body[2].y = 0.55 + pad;
  body[3].y = -body[2].y;
  body.insert(body.begin() + 2, left);
  body.push_back(right);
  return body;
}
}  // namespace wgai
