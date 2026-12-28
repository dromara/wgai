package org.jeecg.modules.ros2.service;
import org.springframework.web.socket.*;
import org.springframework.web.socket.client.WebSocketClient;
import java.lang.reflect.*;
import com.google.gson.*;
import org.springframework.util.concurrent.SettableListenableFuture;
public class GridChannelCheck {
 static <T> T fake(Class<T> c,InvocationHandler h){return c.cast(Proxy.newProxyInstance(c.getClassLoader(),new Class[]{c},h));}
 public static void main(String[] args)throws Exception {
 ROS2BridgeService b=new ROS2BridgeService();
 int[] opens={0}, sends={0};
 WebSocketSession main=fake(WebSocketSession.class,(o,m,a)->{if(m.getName().equals("sendMessage"))throw new AssertionError("main");return true;});
 WebSocketClient client=fake(WebSocketClient.class,(o,m,a)->{
 WebSocketHandler handler=(WebSocketHandler)a[0];opens[0]++;
 WebSocketSession grid=fake(WebSocketSession.class,(socket,method,z)->{
 if(method.getName().equals("sendMessage")){
 sends[0]++;
 JsonObject req=new JsonParser().parse(((TextMessage)z[0]).getPayload()).getAsJsonObject();
 if(sends[0]!=2) {
 String payload="{\"op\":\"service_response\",\"id\":"+req.get("id")+",\"values\":{\"map\":{}}}";
 handler.handleMessage((WebSocketSession)socket,new TextMessage(payload.substring(0,12),false));
 handler.handleMessage((WebSocketSession)socket,new TextMessage(payload.substring(12),true));
 }
 }
 return true;});
 SettableListenableFuture<WebSocketSession> f=new SettableListenableFuture<>();f.set(grid);return f;});
 ChassisGeometryCheck.set(b,"session",main); ChassisGeometryCheck.set(b,"webSocketClient",client);
 ChassisGeometryCheck.set(b,"ros2Config",new org.jeecg.modules.ros2.config.ROS2Config());
 for(int i=0;i<3;i++)if((b.callService("/global_costmap/get_costmap","nav2_msgs/srv/GetCostmap",new JsonObject(),50)==null)!=(i==1))throw new AssertionError(i);
 if(opens[0]!=2)throw new AssertionError(); b.closeCostmapChannel(); ManeuverService service=new ManeuverService();
 int[] requests={0};
 ChassisGeometryCheck.set(service,"bridge",new ROS2BridgeService() {
    @Override public JsonObject callService(String name,String type,JsonObject args,long timeout) {
        if(!"/global_costmap/get_costmap".equals(name)) throw new AssertionError(name);
        requests[0]++;
        return requests[0]==2?StateLatticeCheck.costmap(new byte[400*400]):null;
    }
 });
 Method fetch=ManeuverService.class.getDeclaredMethod("freshGrid",String.class);
 fetch.setAccessible(true);
 if(fetch.invoke(service,"固定回库分阶段搜索")==null || requests[0]!=2) throw new AssertionError("retry");
 try {
    fetch.invoke(service,"贴墙直退发车前复核");
    throw new AssertionError("stale grid reused");
 } catch(InvocationTargetException ex) {
    if(!(ex.getCause() instanceof java.io.IOException) || !ex.getCause().getMessage().contains("贴墙直退发车前复核")
            || requests[0]!=4) throw ex;
 }
 System.out.println("PASS fresh grid retry, stage and no stale fallback");
 System.out.println("PASS isolated grid, fragmented response, reuse, timeout and reconnect");
 }
}
