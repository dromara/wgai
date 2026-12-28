package org.jeecg.modules.ros2.service;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public class FastLioCaptureCheck {
    private static void fiveMinutes(LocalizationTrace t) throws Exception {
        RobotHardwareService hw=new RobotHardwareService();
        ObstacleGuardService guard=new ObstacleGuardService();
        ChassisGeometryCheck.set(hw,"obstacleStopDistance",.35);
        ChassisGeometryCheck.set(hw,"manualPowered",true);
        ChassisGeometryCheck.set(hw,"manualMode",0);
        ChassisGeometryCheck.set(guard,"corridorMarginM",.30);
        ChassisGeometryCheck.set(guard,"corridorRangeM",5.);
        ChassisGeometryCheck.set(guard,"bucketM",.05);
        ChassisGeometryCheck.set(guard,"bumperGuardM",2.);
        guard.setReverseMotion(()->true);
        java.lang.reflect.Field field=LocalizationTrace.class.getDeclaredField("navigationCapture");
        field.setAccessible(true);
        Object cap=field.get(t);
        java.lang.reflect.Field start=cap.getClass().getDeclaredField("startedNs");
        start.setAccessible(true);
        long ns=start.getLong(cap);
        byte[] point=java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putFloat(-5.21f).putFloat(.15f).putFloat(0).array();
        for(int i=0;i<3000;i++) {
            if(i==1500) {
                ChassisGeometryCheck.set(hw,"manualPowered",false);
                ChassisGeometryCheck.set(hw,"pendingAutoNav",true);
            }
            long now=ns+100_000_000L*i;
            Map<String,Object> row=t.beginMotionSample(now);
            if(row==null || t.beginMotionSample(now+1)!=null) throw new AssertionError("10Hz");
            double d=guard.updateFromCloud(point,12,1,0,4,8,0,0,0,0,row);
            if(d!=guard.updateFromCloud(point,12,1,0,4,8,0,0,0,0) || !row.containsKey("hitXYZ"))
                throw new AssertionError("trace changes clearance");
            double a=-i*.05;
            double[] p=ChassisGeometryCheck.radar(a);
            t.motionSample(row,now,1000,1000,p[0]+2*Math.sin(a),p[1]+2*(1-Math.cos(a)),a,0,guard,hw);
            if(i==1 && Math.abs((Double)row.get("estimatedRadiusM")-2)>1e-6) throw new AssertionError("radius");
        }
        if(t.beginMotionSample(ns+300_000_000_000L)!=null) throw new AssertionError("timeout");
    }

    public static void main(String[] args) throws Exception {
        for (boolean fail : new boolean[]{false,true}) {
            FastLioCapture probe = new FastLioCapture() {
                @Override Process launch(Path dir, int seconds) throws IOException {
                    if (seconds!=300 || !Files.exists(dir.resolve("probe.py"))) throw new AssertionError();
                    if (fail) throw new IOException();
                    return new ProcessBuilder("python","-c",
                        "import sys,pathlib as p; P=p.Path; P('ready').touch();sys.stdin.read();"+
                        "P('fastlio-delay.json').write_text('{}');P('fastlio-internal.txt').write_text('LIO_STAGE');"+
                        "[P(n).write_text('{}') for n in ['lattice-runtime.json','global-costmap.jsonl','amcl-runtime.json','tf.jsonl','scan.jsonl','amcl-pose.jsonl']];P('status').write_text('ok')")
                        .directory(dir.toFile()).start();
                }
            };
            LocalizationTrace t = new LocalizationTrace();
            Map<String,Object> state=t.startNavigationCapture(Collections.emptyMap());
            probe.start(state);
            if (!(fail?"unavailable":"ready").equals(state.get("fastLioStatus"))) throw new AssertionError(state);
            try { probe.finish(Collections.singletonMap("captureId","other")); throw new AssertionError(); }
            catch (IllegalArgumentException expected) {}
            if(!fail) fiveMinutes(t);
            t.event("test",Collections.emptyMap());
            Map<String,Object> nav = t.finishNavigationCapture((String)state.get("captureId"));
            Map<String,Object> zip = probe.finish(nav);
            if (!zip.equals(probe.finish(nav))) throw new AssertionError();
            Set<String> names=new HashSet<>();
            try(ZipInputStream stream=new ZipInputStream(new ByteArrayInputStream(Base64.getDecoder().decode((String)zip.get("zipBase64"))))){
                ZipEntry e;
                while ((e=stream.getNextEntry())!=null) {
                    names.add(e.getName());
                    if(!fail && e.getName().equals("navigation-capture.json")) {
                        com.fasterxml.jackson.databind.JsonNode root=new com.fasterxml.jackson.databind.ObjectMapper()
                            .disable(com.fasterxml.jackson.core.JsonParser.Feature.AUTO_CLOSE_SOURCE).readTree(stream);
                        int manual=0,auto=0;
                        for(com.fasterxml.jackson.databind.JsonNode row:root.path("samples")) {
                            if(!"motion-radar".equals(row.path("source").asText())) continue;
                            if("manual".equals(row.path("control").asText())) manual++;
                            if("auto".equals(row.path("control").asText())) auto++;
                            if(row.path("guardSweepXY").size()!=7 || row.path("footprintXY").size()!=4 ||
                                    !row.path("radar").path("reverseFrame").asBoolean() || row.path("hitXYZ").size()!=3)
                                throw new AssertionError("incomplete geometry");
                        }
                        if(manual!=1500 || auto!=1500 || root.path("droppedSamples").asInt()!=0)
                            throw new AssertionError("samples "+manual+"/"+auto);
                    }
                }
            }
            if (!names.contains("navigation-capture.json") || !names.contains("fastlio-status.txt") ||
                names.contains("fastlio-delay.json")==fail || names.contains("fastlio-internal.txt")==fail) throw new AssertionError(names);
            probe.close();
            if (!fail && (!names.containsAll(Arrays.asList("lattice-runtime.json","global-costmap.jsonl","amcl-runtime.json","tf.jsonl","scan.jsonl","amcl-pose.jsonl"))
                    || !"ok".equals(zip.get("fastLioStatus")))) throw new AssertionError(names);
            System.out.println("PASS "+names);
        }
    }
}
