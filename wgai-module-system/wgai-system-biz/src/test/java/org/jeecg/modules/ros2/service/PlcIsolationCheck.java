package org.jeecg.modules.ros2.service;

import java.net.Socket;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.lang.reflect.Method;

public class PlcIsolationCheck {
    static class Channel extends PlcNetworkChannel {
        Channel(String name,int port) throws Exception {
            super("127.0.0.1",102,0,1);
            simulate(name,port);
        }
        // No network connection. Simulate the socket replacement after a successful S7 handshake.
        void simulate(String name,int port) throws Exception {
            socket=new Socket();
            Link next=new Link(socket);
            next.route=describe("192.168.2.55",port,"192.168.2.20",102,name,name,"tcp-route");
            java.lang.reflect.Field link=PlcNetworkChannel.class.getDeclaredField("link");
            link.setAccessible(true);
            link.set(this,next);
        }
        void offline() throws Exception { socket.close(); }
        boolean failWrite;
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1),stop=new CountDownLatch(1);
        int writes;
        @Override public byte[] readByte(String addr,int length) {
            started.countDown();
            try { if(!release.await(6,TimeUnit.SECONDS)) throw new AssertionError("feedback timeout"); }
            catch(InterruptedException e) {throw new AssertionError(e);}
            return new byte[length];
        }
        @Override public void writeBoolean(String address,boolean value) {
            if("V1001.4".equals(address) && value) stop.countDown();
            writes++;
        }
        @Override public void writeInt16(String address,short value) {
            if(failWrite) throw new IllegalStateException("simulated failure");
            if(value!=0) throw new AssertionError("powered during stop");
            writes++;
        }
    }
    private static void routeChecks() {
        String dev=PlcNetworkChannel.device("192.168.2.20 from 192.168.2.55 dev enx00ab uid 1000 cache");
        if(!"enx00ab".equals(dev) || PlcNetworkChannel.device("unreachable")!=null
                || !"UNKNOWN".equals(PlcNetworkChannel.type("br0"))) throw new AssertionError("route parser");
        Map<String,Object> mixed=PlcNetworkChannel.describe("192.168.2.55",51000,"192.168.2.20",102,"wlp2s0",dev,"tcp-route");
        if(!Boolean.TRUE.equals(mixed.get("interfaceMismatch")) || !"WIFI".equals(mixed.get("sourceType"))
                || !"ETHERNET".equals(mixed.get("routeType")) || !mixed.get("summary").toString().contains("不一致"))
            throw new AssertionError("source/route conflict hidden");
        Map<String,Object> unknown=PlcNetworkChannel.describe("192.168.2.55",51000,"192.168.2.20",102,"wlan0",null,"socket");
        if(!"UNKNOWN".equals(unknown.get("routeType")) || !"WIFI".equals(unknown.get("sourceType")))
            throw new AssertionError("inferred route from address alone");
    }

    private static void verifyNetwork(RobotHardwareService hw,Map<String,Object> capture,Channel driver,
                                      Channel reader,Channel priority) throws Exception {
        Map<?,?> channels=(Map<?,?>)hw.plcInfo().get("channels");
        Map<?,?> control=(Map<?,?>)channels.get("controlNetwork"), feedback=(Map<?,?>)channels.get("feedbackNetwork"),
                stop=(Map<?,?>)channels.get("emergencyNetwork");
        if(!"ETHERNET".equals(control.get("routeType")) || !"WIFI".equals(feedback.get("routeType"))
                || !Long.valueOf(4).equals(control.get("successfulWrites")) || !Long.valueOf(0).equals(feedback.get("successfulWrites"))
                || !Long.valueOf(2).equals(stop.get("successfulWrites")) || !"V1001.4".equals(stop.get("lastWriteAddress")))
            throw new AssertionError("wrong write attribution "+channels);
        String wire=PlcNetworkChannel.description(driver);
        if(!wire.contains("enx00ab（有线网口）") || !wire.contains("成功写入=4 次") ||
                !PlcNetworkChannel.description(reader).contains("wlp2s0（Wi-Fi）"))
            throw new AssertionError("missing interface or counter in command log");
        Map<?,?> diagnostics=(Map<?,?>)capture.get("plcDiagnostics");
        if(!"connectionId".equals(((String[])diagnostics.get("columns"))[6])) throw new AssertionError("missing column");
        for(Object value:(java.util.List<?>)diagnostics.get("rows")) {
            Object[] row=(Object[])value;
            Channel client="control".equals(row[1]) ? driver : "feedback".equals(row[1]) ? reader :
                    "emergency".equals(row[1]) ? priority : null;
            if(client==null ? row[6]!=null : !Long.valueOf(PlcNetworkChannel.id(client)).equals(row[6]))
                throw new AssertionError("wrong timing id "+java.util.Arrays.toString(row));
        }
        driver.failWrite=true;
        Method write=RobotHardwareService.class.getDeclaredMethod("writeInt16",String.class,int.class);
        write.setAccessible(true);
        try { write.invoke(hw,"V1004",0); throw new AssertionError("expected write failure"); }
        catch(java.lang.reflect.InvocationTargetException expected) {
            if(!(expected.getCause() instanceof IllegalStateException)) throw expected;
        }
        if(!Long.valueOf(4).equals(PlcNetworkChannel.snapshot(driver).get("successfulWrites")))
            throw new AssertionError("failed write counted");
        driver.failWrite=false;
        long oldId=PlcNetworkChannel.id(driver);
        driver.offline();
        if(!PlcNetworkChannel.snapshot(driver).isEmpty()) throw new AssertionError("stale socket");
        driver.simulate("wlan0",52000);
        ManualHoldCheck.field("feedbackPLC").set(hw,null);
        ManualHoldCheck.field("stopPLC").set(hw,null);
        Map<String,Object> fallback=hw.plcChannels();
        if(PlcNetworkChannel.id(driver)==oldId || !"WIFI".equals(PlcNetworkChannel.snapshot(driver).get("routeType"))
                || !Long.valueOf(0).equals(PlcNetworkChannel.snapshot(driver).get("successfulWrites"))
                || !"control".equals(fallback.get("emergencyRoute")) || !"control".equals(fallback.get("feedbackRoute")))
            throw new AssertionError("reconnect or fallback error");
        System.out.println("PASS PLC interface conflicts, fallback, reconnect, failed writes and per-connection timing IDs");
    }

    public static void main(String[] args)throws Exception {
        routeChecks();
        RobotHardwareService hw=new RobotHardwareService();
        Channel reader=new Channel("wlp2s0",51001),driver=new Channel("enx00ab",51002),priority=new Channel("enp3s0",51003);
        ManualHoldCheck.field("plcEnabled").set(hw,true);
        ManualHoldCheck.field("s7PLC").set(hw,driver);
        ManualHoldCheck.field("stopPLC").set(hw,priority);
        ManualHoldCheck.field("feedbackPLC").set(hw,reader);
        ((AtomicBoolean)ManualHoldCheck.field("connected").get(hw)).set(true);
        LocalizationTrace trace=new LocalizationTrace();
        ManualHoldCheck.field("localizationTrace").set(hw,trace);
        String id=(String)trace.startNavigationCapture(java.util.Collections.emptyMap()).get("captureId");
        Method heartbeat=RobotHardwareService.class.getDeclaredMethod("channelTrace",boolean.class);
        heartbeat.setAccessible(true);
        heartbeat.invoke(hw,true);
        Method poll=RobotHardwareService.class.getDeclaredMethod("statusReadTick");
        poll.setAccessible(true);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Future<?> read=pool.submit(()->{poll.invoke(hw);return null;});
            if(!reader.started.await(1,TimeUnit.SECONDS)) throw new AssertionError("no read");
            Future<?> halt;
            synchronized(hw) {
                halt=pool.submit(hw::emergencyStop);
                if(!priority.stop.await(1,TimeUnit.SECONDS)) throw new AssertionError("stop waited on monitor");
            }
            halt.get(2,TimeUnit.SECONDS);
            if(read.isDone() || priority.writes!=2 || driver.writes!=4 || !hw.isEmergencyStopActive())
                throw new AssertionError("wrong stop sequence");
            reader.release.countDown();
            read.get(1,TimeUnit.SECONDS);
            java.util.Map<String,Object> capture=trace.finishNavigationCapture(id);
            String json=new com.google.gson.Gson().toJson(capture);
            for(String expected:new String[]{"plc-channels","feedbackRoute","controlSocket","emergencySocket",
                    "feedback.read.","control.writeInt16.","java.lockWait.forceStop","java.lockWait.applyFeedback",
                    "emergency.assert.V1001.4","emergency.clear.V1001.4","pulseLockWaitMs","s7AssertReturnedAfterMs",
                    "zeroCommandsReturnedAfterMs","completedAfterMs","p95Ms"})
                if(!json.contains(expected)) throw new AssertionError("missing "+expected);
            verifyNetwork(hw,capture,driver,reader,priority);
            String full=(String)trace.startNavigationCapture(java.util.Collections.emptyMap()).get("captureId");
            long base=System.nanoTime();
            for(int tick=0;tick<15000;tick++) {
                long n=base+tick*20_000_000L;
                trace.plcTiming("java","lockWait","executeCommand",n,n+500,null);
                trace.plcTiming("control","writeInt16","speed",n,n+1000000,null);
                trace.plcTiming("control","writeInt16","angle",n,n+2000000,null);
                if(tick%10==0) trace.plcTiming("feedback","read","block",n,n+3000000,null);
            }
            trace.plcTiming("control","writeInt16","outside",base,base+301_000_000_000L,null);
            java.util.Map<?,?> report=(java.util.Map<?,?>)trace.finishNavigationCapture(full).get("plcDiagnostics");
            if(((java.util.List<?>)report.get("rows")).size()!=46500 ||
                    ((Number)report.get("dropped")).longValue()!=0) throw new AssertionError("capture window or capacity");
            System.out.println("PASS simulated five-minute 50Hz timings, 46500 rows, zero drops");
            System.out.println("PASS exported channel state, reads, writes, monitor waits and emergency timings");
            System.out.println("PASS emergency asserted during blocked feedback and held Java monitor, zero writes and latch");
        } finally {reader.release.countDown();pool.shutdownNow();driver.offline();reader.offline();priority.offline();}
    }
}
