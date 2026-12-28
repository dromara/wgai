package org.jeecg.modules.ros2.service;

import com.github.xingshuangs.iot.protocol.s7.service.S7PLC;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.lang.reflect.Method;

public class PlcIsolationCheck {
    static class Channel extends S7PLC {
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
            if(value!=0) throw new AssertionError("powered during stop");
            writes++;
        }
    }
    public static void main(String[] args)throws Exception {
        RobotHardwareService hw=new RobotHardwareService();
        Channel reader=new Channel(),driver=new Channel(),priority=new Channel();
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
        } finally {reader.release.countDown();pool.shutdownNow();}
    }
}
