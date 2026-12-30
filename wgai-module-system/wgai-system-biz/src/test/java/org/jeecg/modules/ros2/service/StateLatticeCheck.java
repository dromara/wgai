package org.jeecg.modules.ros2.service;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.*;
import static org.jeecg.modules.ros2.service.CornerPlannerCheck.radar;
import static org.jeecg.modules.ros2.service.NarrowPassageCheck.p;
import static org.jeecg.modules.ros2.service.NarrowPassageCheck.path;

public class StateLatticeCheck {
    private static void rotationField(RotationSafetyService r,String name,Object value)throws Exception {
        java.lang.reflect.Field f=RotationSafetyService.class.getDeclaredField(name);
        f.setAccessible(true); f.set(r,value);
    }

    static void signedSweeps()throws Exception {
        RobotHardwareService hw=new RobotHardwareService();
        java.lang.reflect.Field max=RobotHardwareService.class.getDeclaredField("reverseMaxDistanceM");
        java.lang.reflect.Field rpm=RobotHardwareService.class.getDeclaredField("reverseMaxRpm");
        max.setAccessible(true); rpm.setAccessible(true);
        max.set(hw,10.0); rpm.set(hw,100);
        check(hw.latticeReverseLimit()==10 && hw.allowsParkingReverse(3.03) && !hw.allowsParkingReverse(10.01),"AGV reverse limit");
        int[] writes={0};
        ROS2BridgeService bridge=new ROS2BridgeService() {
            @Override public JsonObject callService(String name,String type,JsonObject request,long timeout) {
                if (name.endsWith("/get_parameters"))
                    return new JsonParser().parse("{\"values\":[{\"type\":3,\"double_value\":0.3},{\"type\":3,\"double_value\":0.5},{\"type\":3,\"double_value\":2.0}]}").getAsJsonObject();
                JsonArray changes=request.getAsJsonArray("parameters");
                check(name.endsWith("/set_parameters_atomically") && changes.size()==1 &&
                      changes.get(0).getAsJsonObject().get("name").getAsString().equals("ManeuverLattice.reverse_limit_m") &&
                      changes.get(0).getAsJsonObject().getAsJsonObject("value").get("double_value").getAsDouble()==10,"limit sync");
                writes[0]++;
                return new JsonParser().parse("{\"result\":{\"successful\":true}}").getAsJsonObject();
            }
        };
        check(LatticeHealth.syncLimits(bridge,.3,.5,hw.latticeReverseLimit()) &&
              LatticeHealth.syncLimits(bridge,.3,.5,2) && writes[0]==1,"sync only changed limits");
        rpm.set(hw,0);
        check(hw.latticeReverseLimit()==0,"disabled reverse");
        double[] origin=radar(0,0,0);
        java.util.function.Predicate<double[][]> wall=box->!NavigationGeometry.cellIntersects(box,0,2.45,.05);
        check(LatticeSweep.blocked(origin,toRadians(3),.50,wall)==null,"small turn near wall");
        check(LatticeSweep.blocked(origin,toRadians(90),.50,wall)!=null,"large turn blocked");
        java.util.function.Predicate<double[][]> corner=box->!NavigationGeometry.cellIntersects(box,2.6,1.85,.05);
        check(LatticeSweep.blocked(origin,toRadians(12),.50,corner)!=null &&
              LatticeSweep.blocked(origin,toRadians(-12),.50,corner)==null,"signed corner");
        check(LatticeSweep.blocked(origin,toRadians(90),.50,
              box->!NavigationGeometry.cellIntersects(box,2.4,2.4,.05))!=null,"intermediate sweep");
        RotationSafetyService r=new RotationSafetyService();
        rotationField(r,"safetyMarginM",.5);
        rotationField(r,"vehicleHeightM",2.3);
        rotationField(r,"cloudWindowMs",1000L);
        rotationField(r,"minCoverage",.80);
        check(!Boolean.TRUE.equals(r.checkTurn(.05,.15).get("canRotate")),"no cloud");
        java.nio.ByteBuffer raw=java.nio.ByteBuffer.allocate(360*12).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i=0;i<360;i++) {
            double a=toRadians(i+.5), range=i==90?2.45:8;
            raw.putFloat((float)(range*cos(a))).putFloat((float)(range*sin(a))).putFloat(1);
        }
        r.updateFromCloud(raw.array(),12,360,0,4,8,origin[0],origin[1],0);
        check(Boolean.FALSE.equals(r.check().get("canRotate")),"legacy circle unchanged");
        check(Boolean.TRUE.equals(r.checkTurn(toRadians(3),.15).get("canRotate")),"live small turn");
        check(Boolean.TRUE.equals(r.checkTurn(toRadians(90),.15).get("obstructed")),"live turn blocked");
        rotationField(r,"lastCloudMs",System.currentTimeMillis()-1500);
        check(!Boolean.TRUE.equals(r.checkTurn(.05,.15).get("canRotate")),"stale cloud");
        // Overall coverage is above 90%, but a left turn would move the nose through a blind sector.
        RotationSafetyService gap=new RotationSafetyService();
        rotationField(gap,"safetyMarginM",.5);
        rotationField(gap,"vehicleHeightM",2.3);
        rotationField(gap,"cloudWindowMs",1000L);
        rotationField(gap,"minCoverage",.80);
        raw.clear();
        for (int i=0;i<360;i++) {
            if(i>=30 && i<48) continue;
            double a=toRadians(i+.5);
            raw.putFloat((float)(8*cos(a))).putFloat((float)(8*sin(a))).putFloat(1);
        }
        gap.updateFromCloud(raw.array(),12,342,0,4,8,origin[0],origin[1],0);
        check(Boolean.TRUE.equals(gap.check().get("canRotate")),"global coverage alone passes");
        java.util.Map<String,Object> left=gap.checkTurn(toRadians(30),.15);
        check(Boolean.FALSE.equals(left.get("canRotate")) && Boolean.TRUE.equals(left.get("coverageInsufficient"))
                && (double)left.get("frontLeftCoverage")<.8,"blind leading corner must veto left turn");
        check(Boolean.TRUE.equals(gap.checkTurn(toRadians(-30),.15).get("canRotate")),"right turn wraps zero, gap outside sweep");
        System.out.println("PASS signed static and live turns, blind corner, intermediate contact, stale cloud, legacy circle");
    }
    static void primitives(Path dir) throws Exception {
        String cfg=LatticePrimitives.install(dir,1.61,18,2.5,2,1.3);
        check(cfg.contains("SmacPlannerLattice") && cfg.contains("allow_reverse_expansion: true")
                && cfg.contains("analytic_expansion_max_length: "+(.75*1.61)) && cfg.contains("smooth_path: false"),"planner configuration");
        JsonObject json=new JsonParser().parse(new String(Files.readAllBytes(dir.resolve("agv_state_lattice.json")),"UTF-8")).getAsJsonObject();
        JsonObject md=json.getAsJsonObject("lattice_metadata");
        JsonArray motions=json.getAsJsonArray("primitives"), angles=md.getAsJsonArray("heading_angles");
        check(motions.size()==md.get("number_of_trajectories").getAsInt() && angles.size()==128,"motion count");
        int[] count=new int[128];
        int prev=0;
        for(JsonElement e:motions) {
            JsonObject m=e.getAsJsonObject();
            int i=m.get("start_angle_index").getAsInt(), j=m.get("end_angle_index").getAsInt();
            check(i>=prev,"grouping");prev=i;count[i]++;
            double start=angles.get(i).getAsDouble();
            check(abs(abs(start-angles.get((i+64)%128).getAsDouble())-PI)<1e-6,"reverse headings");
            JsonArray poses=m.getAsJsonArray("poses");
            List<double[]> path=new ArrayList<>();
            path.add(radar(0,0,start));
            double x=0,y=0;
            for(JsonElement pe:poses) {
                JsonArray pt=pe.getAsJsonArray();
                double nx=pt.get(0).getAsDouble(),ny=pt.get(1).getAsDouble();
                check(pt.get(2).getAsDouble()>=0 && pt.get(2).getAsDouble()<2*PI,"normalized heading");
                check(hypot(x-nx,y-ny)<.05001,"dense");
                x=nx;y=ny;
                path.add(radar(x,y,pt.get(2).getAsDouble()));
            }
            check(abs(x/.05-rint(x/.05))<1e-6 && abs(y/.05-rint(y/.05))<1e-6,"grid endpoint");
            check(abs(NavigationGeometry.wrap(path.get(path.size()-1)[2]-angles.get(j).getAsDouble()))<1e-6,"terminal heading");
            ParkingRouteStore.Segment[] legs=LatticeRoute.split(path.toArray(new double[0][]),.6);
            check(legs.length>0,"decoded");
        }
        for(int n:count) check(n==11,"each heading");
        System.out.println("PASS "+motions.size()+" primitives, grid, inverse headings, pose conversion");
    }
    static void guidedRetry() {
        double[] s=radar(0,0,-PI/2),g=radar(-6,2,PI);
        int[] attempts={0};
        GuidedDeparture planner=new GuidedDeparture(1.61,.15,.3,.6,10,poly->true);
        double[][] result=planner.search(s,g,2.5,System.nanoTime()+1500000000L,path->{
            if(++attempts[0]==1) return false;
            NarrowPassages.Zone z=new NarrowPassages.Zone();
            z.entry=s; z.exit=g; z.maxChanges=8;
            z.segments=LatticeRoute.split(path,.6);
            NarrowPassages.validateSegments(z,.15,1.61,poly->true,
                    new CornerPlanner(.15,.4,.6,.3,3.63,poly->true,.5),false);
            return z.changes==1;
        });
        check(result!=null && attempts[0]==2,"rejected candidate must not end search");
        check(planner.search(s,g,2.5,System.nanoTime(),path->true)==null,"search deadline");
        check(new GuidedDeparture(1.61,.15,.3,.6,0,poly->true)
                .search(s,g,2.5,System.nanoTime()+100000000L,path->true)==null,"reverse disabled");
    }

    static void combined() {
        guidedRetry();
        for (int sign:new int[]{1,-1}) {
            double[][] bend=CornerPlannerCheck.bend(sign);
            check(GridLatticeGuide.find(bend,.15,.40,poly->true)==null,"open bend");
            check(GridLatticeGuide.find(bend,.15,.40,CornerPlannerCheck::tight)!=null,"tight bend");
        }
        check(GridLatticeGuide.find(path(-2,7),.15,.40,poly->false)==null,"straight corridor");
        double[][] route={radar(0,0,0),radar(1,0,0),radar(1,.4,0),radar(1,.4,PI/2),radar(1,-.6,PI/2)};
        NarrowPassages.Zone z=new NarrowPassages.Zone();
        z.entry=route[0]; z.exit=route[4]; z.segments=LatticeRoute.split(route,.6);
        String[] modes={"previewForward","shift","rotate","previewReverse"};
        for(int i=0;i<4;i++) check(z.segments[i].mode.equals(modes[i]),"mode "+i);
        CornerPlanner planner=new CornerPlanner(.15,.4,.6,.3,3.6,poly->true);
        NarrowPassages.validateSegments(z,.15,1.61,poly->true,planner,false);
        for (int vertices:new int[]{8,48}) {
            CornerPlanner blocked=new CornerPlanner(.15,.4,.6,.3,3.6,poly->poly.length!=vertices);
            try {
                NarrowPassages.validateSegments(z,.15,1.61,poly->true,blocked,false);
                throw new AssertionError("blocked sweep accepted");
            } catch (NarrowPassages.BlockedSweep e) {
                check(e.segment==(vertices==8?2:3) && e.polygon.length==vertices
                        && e.action.contains(vertices==8?"横移":"整圆"),"sweep segment diagnostic");
            }
        }
        NarrowPassageCheck.expectReject(()->NarrowPassages.validateSegments(z,.15,1.61,poly->false,planner,false));
        NarrowPassageCheck.expectReject(()->LatticeRoute.split(new double[][]{radar(0,0,0),radar(.4,.4,0)},.6));
        check(LatticeRoute.split(new double[][]{radar(0,0,0),radar(0,1.2,0)},.6).length==2,"shift limit");
    }
    static JsonObject costmap(byte[] cells) {
        JsonObject response=new JsonParser().parse("{map:{header:{frame_id:map},metadata:{size_x:400,size_y:400,resolution:0.05,origin:{position:{x:-10,y:-10},orientation:{z:0}}}}}").getAsJsonObject();
        response.getAsJsonObject("map").addProperty("data",Base64.getEncoder().encodeToString(cells));
        return response;
    }

    static void configureRadar(ObstacleGuardService guard)throws Exception {
        for(String key:new String[]{"corridorRangeM","corridorMarginM","bucketM","minPoints","bumperGuardM","straightAngleDeg"}) {
            java.lang.reflect.Field f=ObstacleGuardService.class.getDeclaredField(key);
            f.setAccessible(true);
            if(key.equals("minPoints")) f.setInt(guard,3);
            else f.setDouble(guard,key.equals("corridorRangeM")?8:key.equals("bucketM")?.1:key.equals("corridorMarginM")?.3:1);
        }
    }

    private static double scanWall(ObstacleGuardService g,float x,float y,double shift,double angle) {
        java.nio.ByteBuffer points=java.nio.ByteBuffer.allocate(12*10).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<5;i++) points.putFloat(.62f).putFloat(.02f*i).putFloat(0);
        for(int i=0;i<5;i++) points.putFloat(x).putFloat(y).putFloat(0);
        return g.updateFromCloud(points.array(),12,10,0,4,8,shift,0,0,angle);
    }

    static void liveRelease() throws Exception {
        ObstacleGuardService base=new ObstacleGuardService();
        configureRadar(base);
        ObstacleGuardService g=base.predictionGuard();
        boolean[] reverse={true},active={true};
        g.setReverseMotion(()->reverse[0]);
        ObstacleGuardService.WallRelease token=new ObstacleGuardService.WallRelease(
                new double[3],new double[3],.36,()->active[0],(x,y)->Math.abs(x-.62)<.01 && Math.abs(y)<.1);
        check(scanWall(g,2,0,0,0)<.19,"ordinary reverse retains front stop");
        g.setWallRelease(token);
        check(scanWall(g,2,0,0,0)>=.19 && g.hasReleaseFrame(token),"mapped front wall permits departure");
        check(scanWall(g,2,0,-.06,0)>=.19,"receding wall");
        check(scanWall(g,-5.1f,0,0,0)<.19,"rear veto");
        check(scanWall(g,-1,1.23f,0,0)<.19 && scanWall(g,-1,-.93f,0,0)<.19,"side veto");
        check(scanWall(g,.59f,0,0,0)<.19,"unmatched front veto");
        check(scanWall(g,2,0,0,2)<.19 && scanWall(g,2,0,.02,0)<.19,"turn or advancing veto");
        active[0]=false;
        check(scanWall(g,2,0,0,0)<.19,"expired authorization");
        g.setWallRelease(null); reverse[0]=false;
        check(scanWall(g,2,0,0,0)<.19 && g.hasReleaseFrame(null),"front guard restored");
        System.out.println("PASS live wall release, rear, sides, steering, motion, stale and reset");
    }

    static void wallRetreat() {
        double[] start=radar(0,0,0),back=ManeuverService.retreatPose(start,.4);
        byte[] cells=new byte[400*400];
        cells[200*400+261]=(byte)254;
        LatticeCollisionSnapshot front=new LatticeCollisionSnapshot(costmap(cells));
        check(!front.clear(org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(start,0,.15))
                && NarrowPassages.retreatClear(start,back,.15,front::clear),"only front padding recedes");
        double needed=ManeuverService.releaseDistance(start,.15,1,front::clear);
        check(needed>0 && needed<.15 && !front.clear(org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(
                ManeuverService.retreatPose(start,needed-.01),0,.15)),"first clear centimetre");
        check(!NarrowPassages.retreatClear(start,radar(-.4,.01,0),.15,front::clear)
                && !NarrowPassages.retreatClear(start,radar(-.4,0,.01),.15,front::clear),"straight reverse only");
        cells[200*400+261]=(byte)255;
        check(!new LatticeCollisionSnapshot(costmap(cells)).known(
                org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(start,0,.15)),"unknown front veto");
        for(int cell:new int[]{200*400+258,222*400+200,200*400+141}) {
            cells=new byte[400*400]; cells[cell]=(byte)254;
            LatticeCollisionSnapshot hit=new LatticeCollisionSnapshot(costmap(cells));
            check(!NarrowPassages.retreatClear(start,back,.15,hit::clear),"body, side or rear veto");
        }
        double[] from=ManeuverService.retreatPose(radar(1.62,-.47,toRadians(-77.9)),.4);
        double[] goal=radar(1.69,-1.74,toRadians(-92.3));
        double[][] curve=ManeuverService.retreatArc(from,goal,1.61);
        check(curve!=null && NarrowPassages.distance(curve[curve.length-1],goal)<1e-6,"arc rejoins target");
    }

    static void stagedTurn() {
        double[] start=radar(.36,1.43,toRadians(-80.7)), goal=radar(.77,-.75,toRadians(84.5));
        LatticeCollisionSnapshot map=new LatticeCollisionSnapshot(costmap(new byte[400*400]));
        double[] opening=map.opening(start,()->false,Long.MAX_VALUE);
        check(opening!=null && map.opening(start,()->true,Long.MAX_VALUE)==null,"turn opening cancellation");
        java.util.function.Predicate<double[][]> free=poly->true;
        CornerPlanner checks=new CornerPlanner(.15,.4,.6,.30,3.63,free,.50);
        java.util.function.Predicate<double[][]> valid=path->{
            NarrowPassages.Zone z=new NarrowPassages.Zone();
            z.entry=path[0];z.exit=path[path.length-1];z.maxChanges=8;
            try {
                z.segments=LatticeRoute.split(path,.6);
                NarrowPassages.validateSegments(z,.15,1.61,free,checks,false);
                return true;
            } catch(IllegalArgumentException e) {return false;}
        };
        BayTurn search;
        double[] far=CornerPlannerCheck.radar(-25,0,0),entry=CornerPlannerCheck.radar(0,-3,-PI/2);
        double[] anchor=NarrowPassages.center(BayTurn.openingAnchor(far,entry));
        check(hypot(anchor[0],anchor[1])<1e-6,"anchor at intersection for distant entry");
        double[][] distant=new BayTurn(1.61,.6,valid,()->false,System.nanoTime()+2500000000L)
                .search(far,entry,anchor,valid);
        check(distant!=null && NarrowPassages.distance(distant[0],far)<1e-6 &&
                NarrowPassages.distance(distant[distant.length-1],entry)<1e-6,"long aisle return");
        search=new BayTurn(1.61,.6,valid,()->false,System.nanoTime()+2500000000L);
        int[] accepted={0};
        double[][] path=search.search(start,goal,opening,candidate->valid.test(candidate) && ++accepted[0]>1);
        check(path!=null && accepted[0]==2 && NarrowPassages.distance(path[0],start)<1e-6 &&
                NarrowPassages.distance(path[path.length-1],goal)<1e-6 &&
                abs(NavigationGeometry.wrap(path[path.length-1][2]-goal[2]))<1e-6,"staged return joins exact entry after veto");
        check(new BayTurn(1.61,.6,edge->false,()->false,Long.MAX_VALUE)
                .search(start,goal,opening,valid)==null,"blocked edges cannot connect");
        check(new BayTurn(1.61,.6,valid,()->true,Long.MAX_VALUE)
                .search(start,goal,opening,valid)==null,"cancel staged search");
    }

    static void radarVeto()throws Exception {
        byte[] cells=new byte[400*400];
        for(int row=222;row<=224;row++) cells[row*400+264]=(byte)254;
        ObstacleGuardService live=new ObstacleGuardService();
        configureRadar(live);
        long stamp=live.getLastUpdateMs();
        LatticeCollisionSnapshot map=new LatticeCollisionSnapshot(costmap(cells));
        double[] pose=radar(0,0,0);
        RouteRadar strict=new RouteRadar(live,map,.35);
        check(!strict.shiftStart(pose) && strict.rejection.contains("0.35"),"stop distance veto");
        check(new RouteRadar(live,map,.15).shiftStart(pose),"stop distance change");
        java.lang.reflect.Field margin=ObstacleGuardService.class.getDeclaredField("corridorMarginM");
        margin.setAccessible(true);margin.setDouble(live,0);
        check(new RouteRadar(live,map,.35).shiftStart(pose),"corridor width change");
        GuidedDeparture mix=new GuidedDeparture(1.61,.15,.30,.60,10,poly->true);
        CornerPlanner checks=new CornerPlanner(.15,.4,.6,.3,3.63,poly->true,.5);
        RouteRadar empty=new RouteRadar(live,new LatticeCollisionSnapshot(costmap(new byte[400*400])),.35);
        double[] start=radar(0,0,-PI/2),goal=radar(-6,2,PI);
        double[][] found=mix.adjust(start,goal,2.5,empty,checks,()->false,System.nanoTime()+2500000000L,path->{
            NarrowPassages.Zone z=new NarrowPassages.Zone();
            z.entry=start; z.exit=goal; z.maxChanges=8;
            z.segments=LatticeRoute.split(path,.6);
            NarrowPassages.validateSegments(z,.15,1.61,poly->true,checks,false);
            return empty.clear(z.segments);
        });
        check(found!=null && mix.spinsTried>0 && mix.changesTried>0 && mix.shiftsTried>0,"combined maneuver search");
        double[] nose=radar(0,0,PI/2);
        double[][] forwardGuide={nose,radar(0,.5,PI/2),goal};
        double approach=GuidedDeparture.departure(forwardGuide,2,nose,goal);
        check(abs(approach+2)<1e-6,"forward departure intersects goal tangent");
        double[][] reversing={start,radar(0,2,-PI/2),radar(0,1,-PI/2)};
        check(abs(GuidedDeparture.departure(reversing,2,start,goal)-2)<1e-6,"reverse cusp preserved");
        check(mix.searchWithAdjustments(nose,goal,approach,empty,checks,()->true,path->true)==null,
                "forward departure cancellation");
        check(mix.searchWithAdjustments(nose,goal,approach,empty,checks,()->false,path->{
            NarrowPassages.Zone z=new NarrowPassages.Zone();
            z.entry=nose; z.exit=goal; z.maxChanges=8;
            z.segments=LatticeRoute.split(path,.6);
            NarrowPassages.validateSegments(z,.15,1.61,poly->true,checks,false);
            return empty.clear(z.segments);
        })!=null,"forward guide can reach goal");
        double[] straightGoal=radar(0,-2, -PI/2);
        int[] hits={0};
        double[][] bridge=mix.adjust(start,straightGoal,2,empty,checks,()->false,System.nanoTime()+2500000000L,path->{
            if(++hits[0]==1) return false;
            return mix.connections>0 && NarrowPassages.distance(path[0],start)<1e-6
                    && NarrowPassages.distance(path[path.length-1],straightGoal)<1e-6
                    && empty.clear(LatticeRoute.split(path,.6));
        });
        check(bridge!=null && mix.reverseExpanded>0 && mix.connections>0,"bidirectional splice");
        check(mix.adjust(start,goal,2.5,empty,checks,()->true,System.nanoTime()+100000000L,path->true)==null,"cancel mixed search");
        check(live.getLastUpdateMs()==stamp && live.getClearanceM()==Double.MAX_VALUE,"synthetic scan leaked into live guard");
    }

    static class Bridge extends NarrowPassageCheck.Bridge {
        @Override public JsonObject callService(String name,String type,JsonObject request,long timeout) {
            if(name.equals("/global_costmap/get_costmap")) {
                byte[] cells=new byte[400*400];
                if (scenario==17 || (scenario==16 && gridPlans==1))
                    for (int row=198;row<=202;row++) cells[row*400+300]=(byte)254;
                if(scenario==7 || scenario==11) cells[200*400+102]=(byte)254;
                return costmap(cells);
            }
            return super.callService(name,type,request,timeout);
        }
        int planned, scenario, gridPlans;
        @Override double[][] previewGuide(double[] start,double[] goal) throws java.io.IOException {
            gridPlans++;
            if (scenario>=13) {
                if ((scenario<=15 && gridPlans==1) || scenario==14) throw new Nav2PreviewPlanner.GuideUnavailable("No action server available");
                return previewBetween(start,goal,"guide");
            }
            if(scenario>=10) throw new Nav2PreviewPlanner.BlockedPose("grid occupancy",
                    scenario==12?goal:start,scenario!=12,true);
            if (scenario==2 || scenario==3 || scenario>=7) throw new Nav2PreviewPlanner.NoRoute("grid blocked");
            double[][] grid=previewBetween(start,goal,"guide");
            if (scenario>=4) grid[21]=p(1.8);
            return grid;
        }
        @Override double[][] previewShortLattice(double[] start,double[] end,String label) throws java.io.IOException {
            planned++;
            if (scenario>=16) throw new java.io.IOException("local planner unavailable");
            check(gridPlans==1,"guide must precede lattice");
            if(scenario>=7) {
                if(planned==1 && scenario!=10) throw new Nav2PreviewPlanner.NoRoute("primary blocked");
                if(planned>2) throw new Nav2PreviewPlanner.NoRoute("no other retreat");
                check((scenario==8 || scenario==9 || scenario==10) && Math.abs(start[0]-p(-2.4)[0])<1e-6,"rear sweep veto or retreat start");
                double[][] tail=new double[scenario==9?48:38][];
                for(int i=0;i<tail.length;i++) tail[i]=p(-2.4+i*.2);
                return tail;
            }
            if (scenario>=4) {
                check(start[0]>p(-2)[0] && end[0]<p(7)[0],"bounded approach and exit");
                if (scenario==4) throw new Nav2PreviewPlanner.NoRoute("no path");
                if (scenario==6) return new double[][]{p(-2),p(7)};
                int n=(int)ceil(end[0]-start[0]);
                double[][] local=new double[n+3][];
                local[0]=start; local[n+2]=end;
                for(int i=0;i<=n;i++) local[i+1]=new double[]{start[0]+(end[0]-start[0])*i/n,start[1]+.2,0};
                return local;
            }
            if (scenario==3) throw new Nav2PreviewPlanner.NoRoute("no path");
            return previewBetween(start,end,label);
        }
        @Override public CompletableFuture<Integer> followParkingPath(JsonObject args){
            if (scenario!=0) {
                completion=new CompletableFuture<>(); paths++; return completion;
            }
            check(gridPlans==3 && planned==0,"plan both grid connections before moving");
            int size=args.getAsJsonObject("path").getAsJsonArray("poses").size();
            check(size==new int[]{11,21,16}[paths],"saved path kept");
            completion=new CompletableFuture<>(); paths++;return completion;
        }
    }
    static void saved(Path dir,int scenario)throws Exception {
        Files.write(dir.resolve("test.yaml"),new byte[]{1});
        Files.write(dir.resolve("test.pgm"),new byte[]{2});
        if(scenario==0) {
            NarrowPassages store=new NarrowPassages();
            NarrowPassages.Request request=NarrowPassageCheck.request();
            request.token=store.begin(NarrowPassages.draft(request,NarrowPassages.revision(dir,"test"),"teach"));
            for(double[] point:path(0,4))store.sample(point,1,0,null);
            request.token=store.preview(store.end(request,false)).token;
            store.update(dir,request,false);
        }
        Bridge b=new Bridge(); b.scenario=scenario;
        NarrowPassageCheck.Hardware hw=new NarrowPassageCheck.Hardware();
        Nav nav=new Nav();Push push=new Push();
        NavigationRuntimeCheck.Map map=new NavigationRuntimeCheck.Map(){
            public boolean stateLatticeEnabled(){return true;}
            public double getStaticMapResolution(){return .05;}
            public String navigationMapName(){return "test";}
            public Path passageDirectory(){return dir;}
            public boolean knownFreeSweep(double[][] p){return scenario>=7 || scenario<4 || hypot(p[0][0]-p[1][0],p[0][1]-p[1][1])<2.8;}
        };
        ManeuverService s=service(b,map,hw,nav,push);
        set(s,"enabled",true);set(s,"corridorShift",true);set(s,"corridorShiftMaxM",.6);
        set(s,"corridorTightM",.4);set(s,"lateralMaxM",1.);
        set(s,"timeoutMs",10000L);set(s,"rotationSafety",new RotationSafetyService());
        ObstacleGuardService live=new ObstacleGuardService(){
            public long getAgeMs(){return 0;}
            public double getClearanceM(){return 2;}
            public double planningRadiusM(){return 1.61;}
            long getLastUpdateMs(){return scenario==15 ? 0 : System.currentTimeMillis();}
        };
        configureRadar(live);
        if(scenario>=7) {
            set(s,"rearCoverageVerified",true);
            java.lang.reflect.Field rpm=RobotHardwareService.class.getDeclaredField("reverseMaxRpm");
            java.lang.reflect.Field distance=RobotHardwareService.class.getDeclaredField("reverseMaxDistanceM");
            rpm.setAccessible(true); distance.setAccessible(true);
            rpm.set(hw,100); distance.set(hw,10.);
            live.setReverseMotion(()->true);
            live.updateFromCloud(new byte[0],12,0,0,4,8,0,0,0,0);
        }
        set(s,"guard",live);
        try {
            s.startMission(p(scenario==7 || scenario==8 || scenario>=10?5:7)[0],p(7)[1],0d,0d,false);
            if (scenario!=0) {
                try { NavigationAutoCheck.waitFor(()->b.paths>0 || nav.goals>0 || !s.isRunning()); }
                catch(AssertionError e) {throw new AssertionError("scenario "+scenario+" planned "+b.planned+" "+push.events,e);}
                if (scenario>=13) {
                    check(b.gridPlans==(scenario==15?1:2) && b.paths==0 && nav.goals==(scenario==13 || scenario==16?1:0),
                            "bounded preflight, no restart on stale frame or repeat failure "+scenario+" "+push.events);
                    return;
                }
                check(b.paths==(scenario==2 || scenario==5 || scenario==8 || scenario==10?1:0) && nav.goals==(scenario==1 || scenario==4 || scenario==6?1:0)
                        && b.planned==(scenario==1 || scenario>=11?0:scenario==9?3:scenario==6 || scenario==8?2:1),"guide scenario "+scenario+" "+push.events);
                check(b.gridPlans==1,"only one grid preview");
                if (scenario==11) check(push.events.toString().contains("倒车试算未通过"),"report blocked retreat");
                if (scenario==3) check(push.events.toString().contains("grid blocked"),"report both failures");
                return;
            }
            int from=-2;
            for(int k=1;k<=3;k++) {
                int n=k,end=new int[]{0,4,7}[k-1];
                NavigationAutoCheck.waitFor(()->b.paths==n || !s.isRunning());
                check(nav.goals==0 && b.paths==k && hw.direction==1,"lattice handoff "+push.events);
                for(double x=from+.5;x<=end;x+=.5){b.pose=p(x);Thread.sleep(100);}
                b.completion.complete(4);from=end;
            }
            NavigationAutoCheck.waitFor(()->!s.isRunning());
            check("done".equals(push.events.get(push.events.size()-1).getString("phase")) && hw.direction==null,"done "+push.events);
        } finally {s.destroy();}
    }
    public static void main(String[] args)throws Exception{
        if(args.length==1) primitives(Paths.get(args[0]));
        Path dir=Files.createTempDirectory("agv-lattice");
        try { primitives(dir);wallRetreat();liveRelease();signedSweeps();combined();for (int i=1;i<=17;i++) saved(dir,i);saved(dir,0); }
        finally {
            for(String name:new String[]{"test.yaml","test.pgm","test_passages.json","agv_state_lattice.json"})
                Files.deleteIfExists(dir.resolve(name));
            Files.deleteIfExists(dir);
        }
        stagedTurn();
        radarVeto();
        System.out.println("PASS mixed motion, collision rejection, saved teaching, entry and exit, no unplanned Nav2 goal");
    }
}
