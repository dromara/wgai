package org.jeecg.modules.ros2.service;

import com.github.xingshuangs.iot.protocol.s7.service.S7PLC;
import org.jeecg.modules.ros2.service.RobotHardwareService;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

public class ManualHoldCheck {
    static class RecordingPlc extends S7PLC {
        final List<String> writes = new CopyOnWriteArrayList<>();
        @Override public void writeInt16(String address, short value) { writes.add(address + "=" + value); }
        @Override public void writeBoolean(String address, boolean value) { writes.add(address + "=" + value); }
    }

    static Field field(String name) throws Exception {
        Field f = RobotHardwareService.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        RobotHardwareService hw = new RobotHardwareService();
        RecordingPlc plc = new RecordingPlc();
        field("plcEnabled").set(hw, true);
        field("s7PLC").set(hw, plc);
        ((AtomicBoolean) field("connected").get(hw)).set(true);
        field("testMaxRpm").set(hw, 40);
        field("obstacleStaleMs").set(hw, 1200);
        field("testMaxHoldMs").set(hw, 200);
        RobotHardwareService.PlcStatus status = hw.readStatus();
        status.setSampledAtMs(System.currentTimeMillis());
        status.setUpperComputerMode(true);
        status.setSystemStarted(true);
        status.setHomed(true);
        status.setStraightModeFb(true);
        field("modeSwitchTimeoutMs").set(hw,3000L);
        check(hw.getJogMaxRpm() == 3000, "manual limit independent of test cap");
        for (String mode : new String[]{"rotate","lateral","straight"}) {
            plc.writes.clear();
            hw.selectManualMode(mode);
            int word = "rotate".equals(mode) ? 1 : "lateral".equals(mode) ? 2 : 0;
            check(plc.writes.contains("V1002="+word) && plc.writes.contains("V1004=0")
                    && plc.writes.stream().noneMatch(x -> x.endsWith("=true")), "mode only "+mode);
        }
        status.setFeedbackSpeed(1);
        plc.writes.clear();
        try { hw.selectManualMode("rotate"); throw new AssertionError("moving"); }
        catch (IllegalStateException expected) { check(plc.writes.isEmpty(), "no write while moving"); }
        status.setFeedbackSpeed(0);
        hw.runGuardedJog("forward", 0, 20);
        check(plc.writes.contains("V1004=0") && plc.writes.stream().noneMatch(x -> x.endsWith("=true")),
                "zero speed never asserts a direction");
        hw.setObstacleStopDistance(0.35);
        field("pendingAutoNav").set(hw, true);
        hw.updateObstacleDistance(0.1);
        status.setSampledAtMs(System.currentTimeMillis());
        String token = hw.prepareManual();
        status.setSampledAtMs(System.currentTimeMillis());
        plc.writes.clear();
        hw.startManual(token, "forward", 3000, 15);
        hw.updateObstacleDistance(2);
        hw.updateObstacleDistance(0.1);
        for (int i=0; i<6; i++) {
            Thread.sleep(85);
            status.setSampledAtMs(System.currentTimeMillis());
            hw.renewManual(token);
        }
        check(hw.isTestActive() && plc.writes.lastIndexOf("V1004=3000") > plc.writes.lastIndexOf("V1004=0"),
                "hold survives obstacles and old pulse timeout");
        hw.releaseManual(token);
        check(!hw.isTestActive() && plc.writes.lastIndexOf("V1004=0") > plc.writes.lastIndexOf("V1004=3000"),
                "release stops synchronously");
        try { hw.renewManual(token); throw new AssertionError("late renewal"); }
        catch (IllegalStateException expected) {}
        status.setSampledAtMs(System.currentTimeMillis());
        String stale = hw.prepareManual();
        hw.releaseManual(stale);
        try { hw.startManual(stale,"forward",100,0); throw new AssertionError("late start"); }
        catch (IllegalStateException expected) {}
        token = hw.prepareManual();
        hw.startManual(token, "backward", 100, 0);
        hw.releaseManual(stale);
        check(hw.isTestActive(), "old release cannot stop another session");
        Thread.sleep(500);
        check(!hw.isTestActive(), "missing heartbeats stop");
        plc.writes.clear();
        for (int rpm : new int[]{-1, 3001}) {
            try {
                hw.runGuardedJog("forward", rpm, 0);
                throw new AssertionError("out-of-range write");
            } catch (IllegalArgumentException expected) {
                check(plc.writes.isEmpty(), "out-of-range request writes nothing");
            }
        }
        for(String cmd:new String[]{"rotate-left","rotate-right","lateral-left","lateral-right"}) {
            status.setSampledAtMs(System.currentTimeMillis());
            status.setStraightModeFb(true);status.setRotateModeFb(false);status.setLateralModeFb(false);
            plc.writes.clear();
            token=hw.prepareManual();
            hw.startManual(token,cmd,25,20);
            hw.renewManual(token);
            check(!plc.writes.contains("V1004=25"),"no movement during switching");
            Thread.sleep(10);
            status.setStraightModeFb(false);
            status.setRotateModeFb(cmd.startsWith("rotate"));
            status.setLateralModeFb(cmd.startsWith("lateral"));
            status.setSampledAtMs(System.currentTimeMillis());
            hw.renewManual(token);
            check(plc.writes.contains("V1004=25") && plc.writes.contains((cmd.endsWith("left")?"V1001.5":"V1001.6")+"=true"),cmd);
            hw.releaseManual(token);
            check(!hw.isTestActive(),"release restores");
        }
        hw.emergencyStop();
        check(hw.isEmergencyStopActive(),"emergency held");
        hw.clearEmergencyStopLock();
        check(!hw.isEmergencyStopActive(),"explicit reset");
        hw.emergencyStop();
        ((AtomicBoolean)field("connected").get(hw)).set(false);
        try { hw.clearEmergencyStopLock(); throw new AssertionError("offline reset"); }
        catch (IllegalStateException expected) { check(hw.isEmergencyStopActive(),"keep latch on failed reset"); }
        System.out.println("PASS manual modes, reset, manual hold, release, stale messages, obstacle isolation, timeout and RPM limits");
    }
}

