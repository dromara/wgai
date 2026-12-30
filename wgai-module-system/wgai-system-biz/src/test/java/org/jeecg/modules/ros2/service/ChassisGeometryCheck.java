package org.jeecg.modules.ros2.service;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jeecg.modules.ros2.controller.MapController;

public class ChassisGeometryCheck {
    static void close(double a, double b) {
        if (!(Math.abs(a-b)<1e-8)) throw new AssertionError(a+" != "+b);
    }
    static void set(Object o, String name, Object value) throws Exception {
        Field f=o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(o,value);
    }
    static double[] radar(double yaw) {
        return new double[]{2.45*Math.cos(yaw)+0.15*Math.sin(yaw),2.45*Math.sin(yaw)-0.15*Math.cos(yaw),yaw};
    }
    static double travel(ObstacleGuardService g,double angle,float x,float y){
        byte[] point=ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(x).putFloat(y).putFloat(0).array();
        return g.updateFromCloud(point,12,1,0,4,8,0,0,0,angle);
    }
    @SuppressWarnings("unchecked")
    static void generatedConfiguration(MapController maps, String outline) throws Exception {
        Path root=Files.createTempDirectory("agv-config-");
        Path file=root.resolve("nav2_params_fastlio.yaml"), trees=root.resolve("behavior_trees");
        try {
            set(maps,"stateLatticeEnabled",true);
            set(maps,"globalFootprintPadding",.15);
            set(maps,"reversePenalty",2.5);
            set(maps,"changePenalty",2.);
            set(maps,"nonStraightPenalty",1.3);
            set(maps,"xyGoalTolerance",.30);
            set(maps,"yawGoalTolerance",3.15);
            Method write=MapController.class.getDeclaredMethod("writeNav2Params",String.class,
                    double.class,double.class,double.class,String.class);
            write.setAccessible(true);
            write.invoke(maps,file.toString(),0.,0.,0.,"");
            Map<String,Map<String,Map<String,Object>>> config;
            try (java.io.InputStream stream=Files.newInputStream(file)) {
                config=(Map<String,Map<String,Map<String,Object>>>)new org.yaml.snakeyaml.Yaml().load(stream);
            }
            for(String layer:new String[]{"local_costmap","global_costmap"}) {
                Map<?,?> params=(Map<?,?>)config.get(layer).get(layer).get("ros__parameters");
                if(!outline.equals(params.get("footprint")) || !"base_link".equals(params.get("robot_base_frame"))
                        || !Boolean.FALSE.equals(((Map<?,?>)params.get("obstacle_layer")).get("footprint_clearing_enabled")))
                    throw new AssertionError("wrong outline or clearing policy in "+layer);
                if(layer.equals("global_costmap")) close((Double)params.get("footprint_padding"),.15);
            }
            Map<String,Object> controller=config.get("controller_server").get("ros__parameters");
            if(!((java.util.List<?>)controller.get("goal_checker_plugins")).containsAll(
                    java.util.Arrays.asList("general_goal_checker","approach_goal_checker")))
                throw new AssertionError("goal checker plugins");
            close((Double)((Map<?,?>)controller.get("approach_goal_checker")).get("xy_goal_tolerance"),.08);
            close((Double)((Map<?,?>)controller.get("general_goal_checker")).get("xy_goal_tolerance"),.30);
            Map<?,?> planner=(Map<?,?>)config.get("planner_server").get("ros__parameters").get("ManeuverLattice");
            close((Double)planner.get("max_planning_time"),18.);
            if(!Files.isRegularFile(trees.resolve("navigate_to_pose_precise.xml"))
                    || !Files.isRegularFile(root.resolve("agv_state_lattice.json")))
                throw new AssertionError("missing precision tree or motion primitives");
        } finally {
            for(String tree:new String[]{"navigate_to_pose_precise.xml","navigate_to_pose_no_spin.xml",
                    "navigate_through_poses_no_spin.xml"}) Files.deleteIfExists(trees.resolve(tree));
            Files.deleteIfExists(trees);
            Files.deleteIfExists(root.resolve("agv_state_lattice.json"));
            Files.deleteIfExists(file);
            Files.deleteIfExists(root);
        }
    }

    public static void main(String[] args) throws Exception {
        ObstacleGuardService guard=new ObstacleGuardService();
        MapController maps=new MapController();
        set(maps,"obstacleGuardService",guard);
        close(guard.steeringRadiusM(-45),1.341);
        close(guard.steeringRadiusM(45),1.278);
        close(guard.steeringRadiusM(-25),2.071);
        close(guard.steeringRadiusM(25),1.989);
        close(maps.navigationTurnRadiusM(),1.61);
        for(double sign:new double[]{-1,1}) {
            double k=sign/maps.navigationTurnRadiusM();
            close(guard.drivingCurvature(guard.predictionAngle(k)),k);
            close(guard.requestedCurvature(-.2,-.2*k),k);
        }
        set(maps,"turnRadiusFactor",1.35);
        close(maps.navigationTurnRadiusM(),1.82);
        set(maps,"turnRadiusFactor",.99);
        try { maps.navigationTurnRadiusM();throw new AssertionError("invalid radius factor"); }
        catch(IllegalArgumentException expected) { }
        close(guard.getSteerCenterX(),-2.45);
        close(guard.getSteerCenterY(),.15);
        Method fp=MapController.class.getDeclaredMethod("navFootprint",double.class,double.class);
        fp.setAccessible(true);
        String outline=(String)fp.invoke(null,guard.getSteerCenterX(),guard.getSteerCenterY());
        if (!"[[2.950, -1.050], [2.950, 1.050], [-1.050, 1.050], [-1.050, 0.400], [-2.550, 0.400], [-2.550, -0.400], [-1.050, -0.400], [-1.050, -1.050]]".equals(outline))
            throw new AssertionError(outline);
        set(maps,"turnRadiusFactor",1.2);
        generatedConfiguration(maps,outline);
        RotationSafetyService rotation=new RotationSafetyService();
        set(rotation,"safetyMarginM",.5);
        close(rotation.getCenterOffsetM(),2.45);
        close(rotation.getCenterLeftM(),.15);
        close(rotation.getRequiredRadiusM(),Math.hypot(2.95,1.05)+.5);
        for(int deg=-180;deg<=180;deg++){
            double[] p=radar(Math.toRadians(deg));
            double[][] hull=org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(p,0,.15);
            double[][] straight=org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(p,1,.15);
            double[][] left=org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(p,0,.15,.5);
            double c=Math.cos(p[2]),s=Math.sin(p[2]);
            for(double[] q:new double[][]{{-1.65,.8,0},{-1.65,-.8,0},{-2.55,1.18,0},{-2.55,1.30,0},{-1.65,.56,1},{-1.65,-.56,1},
                    {-2.7,0,1},{-1.21,1.18,1},{-1.1,-1.19,1},{3.1,1.19,1},{0,0,1}}) {
                double x=c*q[0]-s*q[1],y=s*q[0]+c*q[1];
                if(NavigationGeometry.cellIntersects(hull,x,y,.05)!=(q[2]==1)) throw new AssertionError("tail "+deg);
            }
            if(!NavigationGeometry.cellIntersects(straight,4*c,4*s,.05) ||
                    !NavigationGeometry.cellIntersects(left,-2*c-.95*s,-2*s+.95*c,.05))
                throw new AssertionError("sweep "+deg);
            close(ManeuverService.parkingOffset(radar(0),p,false),0);
            close(ManeuverService.parkingOffset(radar(0),p,true),0);
        }
        set(guard,"wheelbaseM",2.1);
        set(guard,"corridorRangeM",5.);
        set(guard,"bucketM",.01);
        set(guard,"straightAngleDeg",1.);
        set(guard,"bumperGuardM",.4);
        set(guard,"minPoints",1);
        for(double angle:new double[]{-45,-25,0,25,45})
            if(travel(guard,angle,.7f,.15f)>.21) throw new AssertionError("bumper "+angle);
        for(double angle:new double[]{25,45}){
            double left=travel(guard,-angle,1f,.9f);
            if (!"左前方".equals(guard.getHitDirection())) throw new AssertionError("left");
            double right=travel(guard,angle,1f,-.6f);
            if (!"右前方".equals(guard.getHitDirection())) throw new AssertionError("right");
            if(left>=5 || Math.abs(left-right)>.011) throw new AssertionError(left+" "+right);
        }
        set(guard,"corridorMarginM",.30);
        for (double sign : new double[]{-1,1}) {
            float y=(float)(.15-sign*1.15);
            guard.setForwardMotion(()->false);
            if (travel(guard,sign*.5,-4.80f,y)<1) throw new AssertionError("clear beside narrow tail");
            guard.setForwardMotion(()->true);
            for (double deg : new double[]{0,.5,5,25,45}) {
                if (travel(guard,sign*deg,-4.80f,y)<1) throw new AssertionError("leaving tail "+sign*deg);
                if (travel(guard,sign*deg,.70f,.15f)>.21) throw new AssertionError("front blocked");
            }
            if (travel(guard,sign*25,-3.10f,(float)(.15+sign*1.08))>.3)
                throw new AssertionError("swinging rear must stop");
            if (travel(guard,sign*25,-3.10f,(float)(.15+sign*1.38))>.3)
                throw new AssertionError("entering rear margin must stop");
        }
        guard.setForwardMotion(()->false);
        guard.setReverseMotion(()->true);
        if(travel(guard,0,-5.21f,.15f)>.22 || !guard.isReverseFrame()) throw new AssertionError("rear bumper");
        if(travel(guard,0,-5.21f,.82f)>.22) throw new AssertionError("rear margin");
        if(travel(guard,0,-5.21f,1.42f)<1.6) throw new AssertionError("side recess");
        if(travel(guard,0,-3.61f,.92f)>.12) throw new AssertionError("reverse chassis shoulder");
        if(travel(guard,0,-5.21f,1.55f)<.35) throw new AssertionError("outside rear corridor");
        for(double sign:new double[]{-1,1}) {
            if(travel(guard,sign*25,.70f,.15f)>.21) throw new AssertionError("front bumper retained");
            if(travel(guard,sign*25,-.6f,(float)(.15+sign*1.14))>.35) throw new AssertionError("reverse nose swing");
            if(travel(guard,sign*25,-3.1f,(float)(.15-sign*1.08))>.35) throw new AssertionError("reverse tail");
            if(travel(guard,sign*25,-.6f,(float)(.15-sign*1.14))<.35) throw new AssertionError("departing margin");
        }
        // Independently move each side edge to a known future reverse pose.
        // The static point at that location must first touch at the prescribed distance.
        set(guard,"corridorMarginM",0.);
        for(double steer:new double[]{-45,-25,-10,10,25,45}) {
            double k=guard.drivingCurvature(steer);
            for(double x:new double[]{-1.8,-.95,1.8}) for(double distance:new double[]{.075,.175,.275}) {
                double yaw=-distance*k,c=Math.cos(yaw),s=Math.sin(yaw);
                double y=Math.copySign(x < -1.05 ? .40 : 1.05,-k*x);
                float px=(float)(ObstacleGuardService.CHASSIS_X+s/k+c*x-s*y);
                float py=(float)(ObstacleGuardService.CHASSIS_Y+(1-c)/k+s*x+c*y);
                double predicted=travel(guard,steer,px,py);
                if(Math.abs(predicted-distance)>.0101)
                    throw new AssertionError("reverse side sweep "+steer+" "+distance+" "+predicted);
            }
        }
        guard.setReverseMotion(()->false);
        if(travel(guard,0,-5.21f,.15f)<.35 || guard.isReverseFrame()) throw new AssertionError("reset direction");
        System.out.println("PASS footprint, TF offset, rotation, parking and mirrored obstacle arcs");
    }
}
