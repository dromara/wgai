package org.jeecg.modules.ros2.service;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;

public class LatticeHealthCheck {
    static class Mock extends ROS2BridgeService {
        boolean connected=true,active=true,listed=true,reverse=true,timeout;
        @Override public boolean isConnected(){return connected;}
        @Override public JsonObject callService(String name,String type,JsonObject args,long timeoutMs){
            JsonObject response=new JsonObject();
            if(timeout) return null;
            if(name.equals("/planner_server/get_state") || name.equals("/controller_server/get_state")) {
                JsonObject state=new JsonObject();
                state.addProperty("id",active?3:2);
                response.add("current_state",state);
            } else {
                check(name.equals("/planner_server/get_parameters"),"read-only services");
                JsonArray values=new JsonArray();
                for(JsonElement key:args.getAsJsonArray("names")) {
                    String k=key.getAsString();
                    JsonObject value=new JsonObject();
                    if(k.equals("planner_plugins")) {
                        JsonArray ids=new JsonArray();
                        ids.add(new JsonPrimitive("GridBased"));
                        if(listed) ids.add(new JsonPrimitive("ManeuverLattice"));
                        value.add("string_array_value",ids);
                    } else if(k.endsWith(".plugin")) value.addProperty("string_value","nav2_smac_planner/SmacPlannerLattice");
                    else if(k.endsWith(".lattice_filepath")) value.addProperty("string_value","test.json");
                    else {value.addProperty("type",1);value.addProperty("bool_value",reverse && k.endsWith("allow_reverse_expansion"));}
                    values.add(value);
                }
                response.add("values",values);
            }
            return response;
        }
    }
    public static void main(String[] args)throws Exception {
        Mock b=new Mock();
        Path f=Paths.get("test.json");
        Map<String,Object> data=new HashMap<>();
        check("active".equals(LatticeHealth.runtime(b,f,data)),"ready");
        b.reverse=false;check("mismatch".equals(LatticeHealth.runtime(b,f,data)),"wrong flags");
        b.listed=false;check("absent".equals(LatticeHealth.runtime(b,f,data)),"only hybrid");
        b.active=false;check("inactive".equals(LatticeHealth.runtime(b,f,data)),"inactive");
        b.listed=true;b.reverse=true;
        LatticeHealth health=new LatticeHealth();
        Map<String,Object> before=health.read(b,true,f,false);
        check(Boolean.TRUE.equals(before.get("listed")) && "matches".equals(before.get("configuration"))
                && "inactive".equals(before.get("runtime")) && "inactive [2]".equals(before.get("plannerState"))
                && Boolean.FALSE.equals(before.get("odomFresh")),"listed but inactive without odometry");
        b.active=true;
        check("active".equals(health.read(b,true,f,true).get("runtime")),"manual refresh after activation");
        b.timeout=true;check("unknown".equals(LatticeHealth.runtime(b,f,data)),"timeout");
        b.connected=false;check("offline".equals(LatticeHealth.runtime(b,f,data)),"offline");
        Path dir=Files.createTempDirectory("smac");
        Path xml=dir.resolve("share/nav2_smac_planner/smac_plugin_lattice.xml");
        Path lib=dir.resolve("lib/libnav2_smac_planner_lattice.so");
        try {
            List<Path> roots=Collections.singletonList(dir);
            check("unseen".equals(LatticeHealth.installed(roots)),"missing");
            Files.createDirectories(xml.getParent());
            Files.write(xml,Collections.singletonList("<library path='nav2_smac_planner_lattice'><class name='nav2_smac_planner/SmacPlannerLattice'/></library>"));
            check("partial".equals(LatticeHealth.installed(roots)),"missing library");
            Files.createDirectories(lib.getParent());Files.write(lib,new byte[]{1});
            check("found".equals(LatticeHealth.installed(roots)),"installed");
        } finally {
            for(Path p:Arrays.asList(xml,lib,lib.getParent(),xml.getParent(),dir.resolve("share"),dir)) Files.deleteIfExists(p);
        }
        System.out.println("PASS plugin files, active, wrong options, absent, inactive, timeout, offline");
    }
}
