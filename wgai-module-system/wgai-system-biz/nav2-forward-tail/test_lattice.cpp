#include "lattice_sweep.hpp"
#include <cassert>
#include <iostream>
struct Point {double x,y;};
struct Map {
  std::vector<unsigned char> data=std::vector<unsigned char>(40000,0);
  int getSizeInCellsX() const {return 200;}
  int getSizeInCellsY() const {return 200;}
  double getResolution() const {return .05;}
  const unsigned char * getCharMap() const {return data.data();}
};
int main()
{
  Map map;
  std::vector<Point> fp{{3.10,-1.20},{3.10,1.20},{-2.70,1.20},{-2.70,-1.20}};
  const double deg=3.141592653589793/180;
  map.data[149*200+100]=254;
  wgai::LatticeSweep turn(map,fp,.30,.50);
  assert(turn.allowsReverse(2.) && !turn.allowsReverse(3.03));
  wgai::LatticeSweep extended(map,fp,.30,.50,10.);
  assert(extended.allowsReverse(3.03) && !extended.allowsReverse(10.1));
  assert(extended.travel(0,0,.8,.8)==0 && extended.travel(0,-.4,0,.4)<0);
  assert(turn.valid(100,100,0,0,0,3*deg));
  assert(!turn.valid(100,100,0,0,0,90*deg));
  assert(turn.valid(100,100,179*deg,0,0,-178*deg));
  map.data.assign(40000,0);
  map.data[137*200+152]=254;
  wgai::LatticeSweep corner(map,fp,.30,.50);
  assert(!corner.valid(100,100,0,0,0,12*deg));
  assert(corner.valid(100,100,0,0,0,-12*deg));
  map.data.assign(40000,0);
  map.data[132*200+100]=255;
  wgai::LatticeSweep shift(map,fp,.30,.50);
  assert(!shift.valid(100,100,0,0,.2,0));
  assert(shift.valid(100,100,0,0,-.2,0));
  assert(shift.valid(100,100,0,.40,0,0));
  assert(!shift.valid(100,1,0,0,-.2,0));
  map.data.assign(40000,0);
  map.data[148*200+148]=254;
  wgai::LatticeSweep arc(map,fp,.30,.50);
  assert(!arc.valid(100,100,0,0,0,90*deg));
  std::vector<Point> stepped{{3.1,-1.2},{3.1,1.2},{-1.2,1.2},{-1.2,.55},
    {-2.7,.55},{-2.7,-.55},{-1.2,-.55},{-1.2,-1.2}};
  map.data.assign(40000,0);
  map.data[120*200+56]=254;
  wgai::LatticeSweep oldBody(map,fp,.30,.50), narrow(map,stepped,.30,.50);
  assert(!oldBody.valid(100,100,0,0,-.2,0));
  assert(narrow.valid(100,100,0,0,-.2,0));
  assert(!narrow.valid(100,100,0,0,.2,0));
  map.data[115*200+56]=255;
  assert(!wgai::LatticeSweep(map,stepped,.30,.50).valid(100,100,0,0,0,3*deg));
  stepped[3].y=.8;
  assert(!wgai::LatticeSweep(map,stepped,.30,.50).valid(100,100,0,0,-.2,0));
  std::cout<<"PASS signed turn, intermediate collision, wrap, lateral margin, unknown, boundary\n";
}
