package org.jeecg.modules.ros2.service;

import com.google.gson.*;
import java.io.IOException;
import java.lang.reflect.*;
import java.util.*;
import org.springframework.web.socket.*;
import org.jeecg.modules.ros2.model.ParkingBay;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;

public final class Nav2PreviewCheck {
    public static void main(String[] args) throws Exception {
        ROS2BridgeService bridge = new ROS2BridgeService() {
            @Override public double[] getEstimatedMapPose() { return new double[]{-6.07,1.33,-.03}; }
            @Override public boolean isAmclAlive(long ms) { return true; }
        };
        List<JsonObject> frames = new ArrayList<>();
        WebSocketSession socket = (WebSocketSession) Proxy.newProxyInstance(
                Nav2PreviewCheck.class.getClassLoader(), new Class<?>[]{WebSocketSession.class},
                (proxy, method, params) -> {
                    if ("isOpen".equals(method.getName())) return true;
                    if (!"sendMessage".equals(method.getName())) throw new AssertionError(method.getName());
                    JsonObject f = new JsonParser().parse(((TextMessage)params[0]).getPayload()).getAsJsonObject();
                    frames.add(f);
                    check("/compute_path_to_pose".equals(f.get("action").getAsString()), "Only planner action");
                    if (frames.size() > 6) return null;
                    JsonObject a = f.getAsJsonObject("args");
                    check("send_action_goal".equals(f.get("op").getAsString()) &&
                            "nav2_msgs/action/ComputePathToPose".equals(f.get("action_type").getAsString()) &&
                            a.get("use_start").getAsBoolean() && "GridBased".equals(a.get("planner_id").getAsString()),
                            "Explicit start and live planner");
                    JsonObject msg = new JsonObject();
                    msg.addProperty("op","action_result");
                    msg.add("action",f.get("action"));
                    msg.addProperty("id","wrong");
                    msg.addProperty("status",6);
                    msg.addProperty("result",false);
                    bridge.onServiceResponse(msg);
                    msg.add("id",f.get("id"));
                    if (frames.size() == 3) {
                        JsonObject error = new JsonObject();
                        error.addProperty("error_code",205);
                        error.addProperty("error_msg","occupied");
                        msg.add("values",error);
                        bridge.onServiceResponse(msg);
                        return null;
                    }
                    if (frames.size() == 4) {
                        msg.addProperty("result",true);
                        msg.add("values",new JsonObject());
                        bridge.onServiceResponse(msg);
                        return null;
                    }
                    msg.addProperty("status",4);
                    msg.addProperty("result",true);
                    JsonObject values = new JsonObject(), path = new JsonObject();
                    JsonArray poses = new JsonArray();
                    poses.add(a.get("start"));
                    poses.add(a.get("goal"));
                    path.add("poses",poses);
                    path.add("header",a.getAsJsonObject("goal").get("header"));
                    values.add("path",path);
                    msg.add("values",values);
                    bridge.onServiceResponse(msg);
                    return null;
                });
        Field session = ROS2BridgeService.class.getDeclaredField("session");
        session.setAccessible(true);
        session.set(bridge,socket);
        ParkingBay bay = new ParkingBay();
        bay.mapName = "test";
        bay.parking = new double[]{0.85,1,Math.PI/2};
        bay.staging = new double[]{0.85,2.89,Math.PI/2};
        ParkingRouteStore.Route route = ParkingRouteStore.customRoute(bay);
        double[] goal = {-6,1.5,Math.PI};
        ManeuverService m = new ManeuverService();
        NavigationRuntimeCheck.set(m,"bridge",bridge);
        NavigationRuntimeCheck.set(m,"hw",new NavigationRuntimeCheck.Hardware());
        List<ParkingPreview.Leg> legs = m.nav2Preview(route, goal);
        check(frames.size()==2 && !bridge.planningPreview() && !bridge.hasOutstandingParkingPath(), "No drive messages");
        JsonObject first = frames.get(0).getAsJsonObject("args"), second = frames.get(1).getAsJsonObject("args");
        check(first.get("start").equals(second.get("goal")) && first.get("goal").equals(second.get("start")), "Swap start/goal");
        JsonObject xy = first.getAsJsonObject("start").getAsJsonObject("pose").getAsJsonObject("position");
        check(Math.abs(xy.get("x").getAsDouble()-0.70)<1e-8 && Math.abs(xy.get("y").getAsDouble()-0.44)<1e-8, "base_link");
        check(legs.size()==4 && Math.abs(legs.get(1).points[1][0]+6)<1e-8 &&
                Math.abs(legs.get(2).points[1][1]-2.89)<1e-8, "Back to radar frame");
        try { m.nav2Preview(route,goal); throw new AssertionError("Rejected goal accepted"); }
        catch(IOException expected) { check(expected.getMessage().contains("起点被占用") && expected.getMessage().contains("occupied") && !bridge.planningPreview() && frames.size()==3, "Fail closed"); }
        m.nav2Preview(route,goal);
        check(frames.size()==6 && frames.get(3).get("args").equals(frames.get(4).get("args"))
                && !frames.get(3).get("id").equals(frames.get(4).get("id")), "Retry same poses with fresh ID");
        try { new Nav2PreviewPlanner().compute(socket,bay.staging,goal,"test",10); throw new AssertionError("Expected timeout"); }
        catch(IOException expected) {
            check(frames.size()==8 && frames.get(6).get("id").equals(frames.get(7).get("id")) &&
                    "cancel_action_goal".equals(frames.get(7).get("op").getAsString()), "Only cancel own planner goal");
        }
        Nav2PreviewPlanner planner = new Nav2PreviewPlanner();
        WebSocketSession blocked = (WebSocketSession) Proxy.newProxyInstance(
                Nav2PreviewCheck.class.getClassLoader(), new Class<?>[]{WebSocketSession.class},
                (proxy, method, params) -> {
                    if ("isOpen".equals(method.getName())) return true;
                    JsonObject f = new JsonParser().parse(((TextMessage)params[0]).getPayload()).getAsJsonObject();
                    frames.add(f);
                    planner.onPlannerLog("GridBased: Starting point in lethal space! Cannot create feasible plan.");
                    f.addProperty("status",6);
                    f.addProperty("result",true);
                    f.add("values",new JsonObject());
                    planner.accept(f);
                    return null;
                });
        try { planner.compute(blocked,bay.staging,new double[]{-6.73,1.96,Math.PI},"去程",1000);
            throw new AssertionError("Collision accepted"); }
        catch(IOException e) { check(frames.size()==9 && e.getMessage().contains("接入点，底盘中心 0.70, 0.44")
                && e.getMessage().contains("lethal space"), "Log-only collision must not retry"); }
        frames.clear();
        double[][] approach = m.previewReturn(route.entry());
        check(frames.size()==1 && !bridge.planningPreview() && Math.abs(approach[0][0]+6.07)<1e-8 &&
                Math.abs(approach[1][1]-2.89)<1e-8, "Preview from current location to entry only");
        frames.clear();
        WebSocketSession noPath = (WebSocketSession) Proxy.newProxyInstance(
                Nav2PreviewCheck.class.getClassLoader(), new Class<?>[]{WebSocketSession.class},
                (proxy, method, params) -> {
                    if ("isOpen".equals(method.getName())) return true;
                    JsonObject f = new JsonParser().parse(((TextMessage)params[0]).getPayload()).getAsJsonObject();
                    frames.add(f);
                    String id=f.getAsJsonObject("args").get("planner_id").getAsString();
                    planner.onPlannerLog(id+": failed to create plan, no valid path found.");
                    f.addProperty("status",6);
                    f.addProperty("result",true);
                    f.add("values",new JsonObject());
                    planner.accept(f);
                    return null;
                });
        try {
            planner.compute(noPath,bay.staging,goal,"普通导航",1000,LatticePrimitives.ID);
            throw new AssertionError("no path accepted");
        } catch (Nav2PreviewPlanner.NoRoute expected) {
            check(frames.size()==1 && LatticePrimitives.ID.equals(
                    frames.get(0).getAsJsonObject("args").get("planner_id").getAsString()),
                    "no duplicate search or alternate planner");
        }
        frames.clear();
        try {
            planner.compute(noPath,bay.staging,goal,Nav2PreviewPlanner.GUIDE,1000);
            throw new AssertionError("grid no path accepted");
        } catch (Nav2PreviewPlanner.NoRoute expected) {
            check(frames.size()==1,"never repeat guide");
        }
        frames.clear();
        WebSocketSession missingServer = (WebSocketSession) Proxy.newProxyInstance(
                Nav2PreviewCheck.class.getClassLoader(),new Class<?>[]{WebSocketSession.class},
                (proxy,method,params)->{
                    if ("isOpen".equals(method.getName())) return true;
                    JsonObject f=new JsonParser().parse(((TextMessage)params[0]).getPayload()).getAsJsonObject();
                    frames.add(f);
                    f.addProperty("status",0);
                    f.addProperty("result",false);
                    f.addProperty("values","No action server available");
                    planner.accept(f);
                    return null;
                });
        try {
            planner.compute(missingServer,bay.staging,goal,Nav2PreviewPlanner.GUIDE,1000);
            throw new AssertionError("absent server accepted");
        } catch (Nav2PreviewPlanner.GuideUnavailable expected) {
            check(frames.size()==1,"only mission may authorize a fresh preview");
        }
        final double[] seconds={18};
        List<Double> writes=new ArrayList<>();
        ROS2BridgeService limited=new ROS2BridgeService(){
            @Override boolean planningPreview(){return true;}
            @Override public boolean isNavMode(){return true;}
            @Override public boolean isAmclAlive(long ms){return true;}
            @Override public JsonObject callService(String name,String type,JsonObject request,long timeout){
                if (name.endsWith("get_parameters"))
                    return new JsonParser().parse("{\"values\":[{\"type\":3,\"double_value\":"+seconds[0]+"}]}").getAsJsonObject();
                JsonObject p=request.getAsJsonArray("parameters").get(0).getAsJsonObject();
                check(p.get("name").getAsString().equals("ManeuverLattice.max_planning_time"),"lattice only");
                seconds[0]=p.getAsJsonObject("value").get("double_value").getAsDouble();
                writes.add(seconds[0]);
                return new JsonParser().parse("{\"result\":{\"successful\":true}}").getAsJsonObject();
            }
        };
        WebSocketSession reject=(WebSocketSession)Proxy.newProxyInstance(Nav2PreviewCheck.class.getClassLoader(),
                new Class<?>[]{WebSocketSession.class},(proxy,method,params)->{
                    if ("isOpen".equals(method.getName())) return true;
                    check(writes.isEmpty(),"preview never changes the shared search budget");
                    throw new IOException("test rejection");
                });
        session.set(limited,reject);
        for (double initial:new double[]{18.,1.5}) {
            seconds[0]=initial;
            try {
                limited.previewShortLattice(bay.staging,goal,"test");
                throw new AssertionError("unexpected success");
            } catch (IOException expected) {
                check(seconds[0]==initial && writes.isEmpty(),"preserve planner timeout");
            }
        }
        System.out.println("PASS Nav2 preview, single guide, short search isolation and release");
    }
}
