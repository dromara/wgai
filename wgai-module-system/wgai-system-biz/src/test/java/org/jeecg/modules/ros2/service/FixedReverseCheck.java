package org.jeecg.modules.ros2.service;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;

public class FixedReverseCheck {
    static void put(RobotHardwareService hw,String name,Object value)throws Exception {
        Field f=RobotHardwareService.class.getDeclaredField(name); f.setAccessible(true);f.set(hw,value);
    }
    static boolean blocked(RobotHardwareService hw,double x)throws Exception {
        hw.updateOdomPose(x,0,System.currentTimeMillis());
        Method m=RobotHardwareService.class.getDeclaredMethod("reverseBlocked");
        m.setAccessible(true);
        return (Boolean)m.invoke(hw);
    }
    public static void main(String[] args)throws Exception {
        RobotHardwareService hw=new RobotHardwareService(){
            @Override synchronized void setParkingPathDirection(Integer d)throws Exception {
                put(this,"parkingPathDirection",d);put(this,"fixedReverse",null);
            }
        };
        put(hw,"reverseMaxRpm",100);put(hw,"reverseMaxDistanceM",2d);put(hw,"parkingReverseMaxDistanceM",10d);
        check(!hw.allowsParkingReverse(6) && hw.allowsFixedReverse(6) && !hw.allowsFixedReverse(11),"separate limits");
        check(!blocked(hw,0) && blocked(hw,2.1),"ordinary navigation limit");
        RobotHardwareService.FixedReverse leg=new RobotHardwareService.FixedReverse(6);
        hw.startFixedReverse(leg);
        check(!blocked(hw,2.1) && !blocked(hw,5.1),"new origin only at the fixed leg");
        hw.setParkingPathDirection(0);
        hw.startFixedReverse(leg);
        check(!blocked(hw,8.0) && blocked(hw,8.11),"resume does not reset the six metre planned length");
        put(hw,"parkingReverseMaxDistanceM",4d);
        check(blocked(hw,5),"live ceiling update");
        hw.setParkingPathDirection(null);
        hw.resetReverseTracker();
        check(!blocked(hw,10) && blocked(hw,12.1),"ordinary navigation restored");
        put(hw,"reverseMaxDistanceM",0d);
        check(!hw.allowsFixedReverse(1) && blocked(hw,10),"global disable");
        System.out.println("PASS ordinary 2m, fixed 6m, pause, live ceiling, restore and disable");
    }
}
