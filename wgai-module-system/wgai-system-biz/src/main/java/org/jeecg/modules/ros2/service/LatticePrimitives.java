package org.jeecg.modules.ros2.service;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static java.lang.Math.*;

/** Humble SmacPlannerLattice control set in base_link, metres and radians. */
public final class LatticePrimitives {
    public static final String ID="ManeuverLattice";
    public static final double GRID=.05;
    private static final int SIDE=16, N=8*SIDE;

    static final class Metadata {
        final double turning_radius, grid_resolution=GRID;
        final int num_of_headings=N;
        final String motion_model="omni";
        final double[] heading_angles=new double[N];
        int number_of_trajectories;
        Metadata(double r) { turning_radius=r; }
    }
    static final class Motion {
        int trajectory_id,start_angle_index,end_angle_index;
        double trajectory_radius,trajectory_length,arc_length,straight_length;
        boolean left_turn;
        final List<double[]> poses=new ArrayList<>();
    }
    final Metadata lattice_metadata;
    final List<Motion> primitives=new ArrayList<>();

    private static double positive(double yaw) {
        double a=yaw%(2*PI);
        return abs(a)<1e-10 || 2*PI-abs(a)<1e-10 ? 0 : (a<0?a+2*PI:a);
    }
    private static int gcd(int a,int b) { return b==0?a:gcd(b,a%b); }

    private static double heading(int i) {
        int k=i%(2*SIDE);
        return (i/(2*SIDE))*PI/2+atan2(min(k,SIDE),k<SIDE?SIDE:2*SIDE-k);
    }

    // Humble NodeLattice selects the nearest primitive, then indexes a 72-bin footprint table.
    static double collisionYaw(double yaw) {
        double best=Double.POSITIVE_INFINITY, selected=0;
        for (int i=0;i<N;i++) {
            double h=heading(i), delta=abs(NavigationGeometry.wrap(h-yaw));
            if (delta<best) { best=delta; selected=h; }
        }
        return NavigationGeometry.wrap(floor(selected/(PI/36))*(PI/36));
    }

    LatticePrimitives(double radius) {
        if (!Double.isFinite(radius) || radius<.1 || radius>50) throw new IllegalArgumentException("State Lattice 转弯半径无效");
        lattice_metadata=new Metadata(radius);
        // Rays through the perimeter of an integer square. Opposite bins must differ by exactly pi.
        double[] unit=new double[N];
        for (int i=0;i<N;i++) {
            int k=i%(2*SIDE), x=k<SIDE?SIDE:2*SIDE-k, y=min(k,SIDE);
            lattice_metadata.heading_angles[i]=heading(i);
            unit[i]=GRID*hypot(x,y)/gcd(x,y);
        }
        for (int i=0;i<N;i++) {
            double h=lattice_metadata.heading_angles[i];
            // Humble adds reverse primitives from the opposite heading, retaining the chassis yaw.
            straight(i,h,ceil(.36/unit[i])*unit[i]);
            for (int sign:new int[]{-1,1}) {
                // Opposite headings are also expanded by Humble. On the axes use that
                // second edge for four cells instead of duplicating the three-cell shift.
                boolean cardinal = i % (2*SIDE) == 0;
                double shift = cardinal ? (i < N/2 ? 3 : 4)*GRID : ceil(.15/unit[i])*unit[i];
                straight(i,h+sign*PI/2,shift);
                int next=(i+sign+N)%N;
                double da=NavigationGeometry.wrap(lattice_metadata.heading_angles[next]-h);
                Motion spin=add(i,next,sign>0);
                int steps=(int)ceil(abs(da)/toRadians(1));
                for (int k=1;k<=steps;k++) spin.poses.add(new double[]{0,0,k==steps?lattice_metadata.heading_angles[next]:positive(h+da*k/steps)});
                for (int bins:new int[]{1,4,8}) {
                    int j=(i+sign*bins+N)%N;
                    arc(i,j,unit[i],unit[j]);
                }
            }
        }
        lattice_metadata.number_of_trajectories=primitives.size();
    }

    private Motion add(int i,int j,boolean left) {
        Motion m=new Motion();
        m.start_angle_index=i; m.end_angle_index=j;
        m.trajectory_id=primitives.size(); m.left_turn=left;
        primitives.add(m);
        return m;
    }

    private void straight(int i,double direction,double length) {
        Motion m=add(i,i,false);
        m.trajectory_length=m.straight_length=length;
        int n=(int)ceil(length/GRID);
        for(int k=1;k<=n;k++) m.poses.add(new double[]{length*cos(direction)*k/n,
                length*sin(direction)*k/n,lattice_metadata.heading_angles[i]});
    }

    // The intersection of the two heading rays lies on the grid. Trim both by
    // R*tan(delta/2) and insert their common tangent arc, preserving exact endpoints.
    private void arc(int i,int j,double u,double v) {
        double h=lattice_metadata.heading_angles[i], end=lattice_metadata.heading_angles[j];
        double delta=NavigationGeometry.wrap(end-h), r=lattice_metadata.turning_radius;
        double trim=r*tan(abs(delta)/2);
        double before=ceil(max(.2,trim)/u)*u-trim, after=ceil(max(.2,trim)/v)*v-trim;
        Motion m=add(i,j,delta>0);
        m.trajectory_radius=r; m.arc_length=r*abs(delta); m.straight_length=before+after;
        m.trajectory_length=m.arc_length+m.straight_length;
        int n=(int)ceil(m.trajectory_length/GRID);
        for(int k=1;k<=n;k++) {
            double d=m.trajectory_length*k/n, a=min(d,before), b=max(0,d-before-m.arc_length);
            double yaw=h+copySign(min(m.arc_length,max(0,d-before))/r,delta);
            double signedR=copySign(r,delta);
            m.poses.add(new double[]{a*cos(h)+signedR*(sin(yaw)-sin(h))+b*cos(end),
                    a*sin(h)+signedR*(cos(h)-cos(yaw))+b*sin(end),k==n?end:positive(yaw)});
        }
    }

    public static String install(Path directory,double radius,double time,double reverse,double change,double nonStraight)
            throws IOException {
        Files.createDirectories(directory);
        Path file=directory.resolve("agv_state_lattice.json").toAbsolutePath();
        byte[] data=new Gson().toJson(new LatticePrimitives(radius)).getBytes(StandardCharsets.UTF_8);
        Path tmp=Files.createFile(directory.resolve("lattice-"+UUID.randomUUID()+".tmp"));
        try {
            Files.write(tmp,data);
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
        // Limit the Reeds-Shepp connector to terminal corrections (< 0.75 rad yaw).
        // A full quarter turn must remain a lattice search, including in-place spin edges.
        double connector = .75*radius;
        double spinCost = radius*(2*PI/N)/GRID;
        return "    "+ID+":\n"
                +"      plugin: nav2_smac_planner/SmacPlannerLattice\n"
                +"      lattice_filepath: '"+file.toString().replace("'","''")+"'\n"
                +"      allow_reverse_expansion: true\n      allow_unknown: false\n      smooth_path: false\n"
                +"      tolerance: 0.05\n      max_planning_time: "+time+"\n"
                +"      reverse_penalty: "+reverse+"\n      change_penalty: "+change+"\n"
                +"      non_straight_penalty: "+nonStraight+"\n      rotation_penalty: "+spinCost+"\n"
                +"      analytic_expansion_max_length: "+connector+"\n      lookup_table_size: 12.0\n";
    }
}
