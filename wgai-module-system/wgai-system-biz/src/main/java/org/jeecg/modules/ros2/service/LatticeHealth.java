package org.jeecg.modules.ros2.service;

import com.google.gson.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Status polls are read-only. Limit synchronization is explicit at planning time. */
public final class LatticeHealth {
    private static final String ID=LatticePrimitives.ID;
    private static final String PLUGIN="nav2_smac_planner/SmacPlannerLattice";
    private static final String LIB="nav2_smac_planner_lattice";
    private long checked;
    private Map<String,Object> cached;

    private static List<Path> prefixes() {
        List<Path> roots=new ArrayList<>();
        String env=System.getenv("AMENT_PREFIX_PATH");
        if(env!=null) for(String prefix:env.split(File.pathSeparator))
            if(!prefix.isEmpty()) roots.add(Paths.get(prefix));
        roots.add(Paths.get("/opt/ros/humble"));
        return roots;
    }

    static String installed(List<Path> roots) {
        boolean partial=false;
        for(Path root:roots) {
            Path share=root.resolve("share/nav2_smac_planner");
            Path xml=share.resolve("smac_plugin_lattice.xml");
            Path lib=root.resolve("lib/lib"+LIB+".so");
            try {
                if(!Files.isDirectory(share) && !Files.isRegularFile(lib)) continue;
                partial=true;
                if(Files.isRegularFile(xml) && Files.size(xml)<65536 && Files.isRegularFile(lib)
                        && Files.isReadable(lib) && Files.size(lib)>0) {
                    String text=new String(Files.readAllBytes(xml),StandardCharsets.UTF_8);
                    if(text.contains(PLUGIN) && text.contains(LIB)) return "found";
                }
            } catch(Exception ignored) { partial=true; }
        }
        return partial?"partial":"unseen";
    }

    private static final String TIME_KEY=ID+".max_planning_time";
    static double planningTime(ROS2BridgeService bridge) throws java.io.IOException {
        JsonObject args=new JsonObject();
        args.add("names",new Gson().toJsonTree(new String[]{TIME_KEY}));
        JsonObject reply=bridge.callService("/planner_server/get_parameters","rcl_interfaces/srv/GetParameters",args,500);
        try {
            JsonObject value=reply.getAsJsonArray("values").get(0).getAsJsonObject();
            double seconds=value.get("double_value").getAsDouble();
            if (value.get("type").getAsInt()==3 && Double.isFinite(seconds) && seconds>0) return seconds;
        } catch (RuntimeException e) { throw new java.io.IOException("无法读取机动规划时限",e); }
        throw new java.io.IOException("机动规划时限无效");
    }

    static boolean setPlanningTime(ROS2BridgeService bridge,double seconds) {
        JsonObject args=new JsonObject(),parameter=new JsonObject(),value=new JsonObject();
        value.addProperty("type",3);
        value.addProperty("double_value",seconds);
        parameter.addProperty("name",TIME_KEY);
        parameter.add("value",value);
        JsonArray parameters=new JsonArray();
        parameters.add(parameter);
        args.add("parameters",parameters);
        JsonObject r=bridge.callService("/planner_server/set_parameters_atomically",
                "rcl_interfaces/srv/SetParametersAtomically",args,900);
        return r!=null && r.has("result") && r.get("result").isJsonObject()
                && r.getAsJsonObject("result").has("successful") && r.getAsJsonObject("result").get("successful").getAsBoolean();
    }

    private static JsonArray params(ROS2BridgeService bridge,String... names) {
        JsonObject args=new JsonObject();
        args.add("names",new Gson().toJsonTree(names));
        JsonObject response=bridge.callService("/planner_server/get_parameters",
                "rcl_interfaces/srv/GetParameters",args,1800);
        if(response==null || !response.has("values")) return null;
        JsonArray values=response.getAsJsonArray("values");
        return values.size()==names.length?values:null;
    }

    // AGV parameters can change after Nav2 startup. Only touch the three
    // declared sweep parameters, never write to an unpatched planner.
    static boolean syncLimits(ROS2BridgeService bridge,double shift,double turn,double reverse) {
        String[] keys={"ManeuverLattice.shift_margin_m","ManeuverLattice.turn_margin_m","ManeuverLattice.reverse_limit_m"};
        double[] limits={shift,turn,reverse};
        JsonArray values=params(bridge,keys);
        if (values==null) return false;
        JsonArray changes=new JsonArray();
        for (int i=0;i<keys.length;i++) {
            JsonObject actual=values.get(i).getAsJsonObject();
            if (!actual.has("type") || actual.get("type").getAsInt()!=3 ||
                    !Double.isFinite(limits[i]) || limits[i]<0) return false;
            if (Double.compare(actual.get("double_value").getAsDouble(),limits[i])==0) continue;
            JsonObject value=new JsonObject(), parameter=new JsonObject();
            value.addProperty("type",3);
            value.addProperty("double_value",limits[i]);
            parameter.addProperty("name",keys[i]);
            parameter.add("value",value);
            changes.add(parameter);
        }
        if (changes.size()==0) return true;
        JsonObject request=new JsonObject();
        request.add("parameters",changes);
        JsonObject reply=bridge.callService("/planner_server/set_parameters_atomically",
                "rcl_interfaces/srv/SetParametersAtomically",request,1800);
        return reply!=null && reply.has("result") && reply.getAsJsonObject("result").get("successful").getAsBoolean();
    }

    private static boolean flag(JsonArray values,int i,boolean expected) {
        JsonObject value=values.get(i).getAsJsonObject();
        return value.get("type").getAsInt()==1 && value.get("bool_value").getAsBoolean()==expected;
    }

    private static int lifecycle(ROS2BridgeService bridge,String node,Map<String,Object> data) {
        try {
            JsonObject res=bridge.callService("/"+node+"_server/get_state","lifecycle_msgs/srv/GetState",
                    new JsonObject(),node.equals("planner")?1500:800);
            if(res==null || !res.has("current_state")) return 0;
            JsonObject current=res.getAsJsonObject("current_state");
            int id=current.get("id").getAsInt();
            String label=current.has("label")?current.get("label").getAsString():"";
            if(label.isEmpty() && id>=0 && id<=4)
                label=new String[]{"unknown","unconfigured","inactive","active","finalized"}[id];
            data.put(node+"State",label+" ["+id+"]");
            return id;
        } catch(RuntimeException invalidReply) { return 0; }
    }

    static String runtime(ROS2BridgeService bridge,Path file,Map<String,Object> data) {
        if(!bridge.isConnected()) return "offline";
        int id=lifecycle(bridge,"planner",data);
        data.put("odomFresh",bridge.getOdomPose(2000)!=null);
        if(id!=3) lifecycle(bridge,"controller",data);
        String config;
        try { config=configuration(bridge,file,data); }
        catch(RuntimeException invalidReply) { config="unknown"; }
        data.put("configuration",config);
        if(id==0) return "unknown";
        if(id!=3) return "inactive";
        return "matches".equals(config)?"active":config;
    }

    private static String configuration(ROS2BridgeService bridge,Path file,Map<String,Object> data) {
        JsonArray plugins=params(bridge,"planner_plugins");
        if(plugins==null) return "unknown";
        JsonArray ids=plugins.get(0).getAsJsonObject().getAsJsonArray("string_array_value");
        if(ids==null) return "unknown";
        boolean listed=ids.contains(new JsonPrimitive(ID));
        data.put("listed",listed);
        if(!listed) return "absent";
        JsonArray values=params(bridge,ID+".plugin",ID+".lattice_filepath",ID+".allow_reverse_expansion",
                ID+".smooth_path",ID+".allow_unknown");
        if(values==null) return "unknown";
        if(!PLUGIN.equals(values.get(0).getAsJsonObject().get("string_value").getAsString())) return "wrongPlugin";
        if(!file.toString().equals(values.get(1).getAsJsonObject().get("string_value").getAsString())
                || !flag(values,2,true) || !flag(values,3,false) || !flag(values,4,false)) return "mismatch";
        return "matches";
    }

    public synchronized Map<String,Object> read(ROS2BridgeService bridge,boolean enabled,Path file,boolean refresh) {
        if(refresh || cached==null || System.nanoTime()-checked>4000000000L) {
            Map<String,Object> data=new LinkedHashMap<>();
            String local=installed(prefixes());
            String state;
            try { state=runtime(bridge,file,data); }
            catch(RuntimeException badResponse) { state="unknown"; }
            data.put("enabled",enabled);
            data.put("runtime",state);
            data.put("installation",("active".equals(state)||"mismatch".equals(state))?"loaded":local);
            data.put("fileReadable",Files.isRegularFile(file) && Files.isReadable(file));
            data.put("checkedAt",System.currentTimeMillis());
            cached=data;
            checked=System.nanoTime();
        }
        Map<String,Object> result=new LinkedHashMap<>(cached);
        result.put("lastPlan",bridge.lastLatticePlan());
        return result;
    }
}
