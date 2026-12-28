package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.Step;
import com.github.xandergos.terraindiffusionmc.world.HeightConverter;
import java.util.*;
import java.util.function.IntBinaryOperator;

/** Reverse connectivity from standing water. Lateral arms share the same graph as the trunk. */
final class FlowGraph {
    private static final class Node {
        final Step column;
        Node first;
        List<Node> others;
        boolean connected;
        Node(Step p) { column=p; }
        void add(Node n) {
            if (first==null) first=n;
            else if (first!=n) {
                if (others==null) others=new ArrayList<>(2);
                others.add(n);
            }
        }
        int highest() {
            int y=first==null ? column.y() : first.column.y();
            if (others!=null) for (Node n:others) y=Math.max(y,n.column.y());
            return y;
        }
    }

    private final Map<Step,Node> nodes=new HashMap<>();
    private final ArrayDeque<Node> pending=new ArrayDeque<>();
    private final List<RiverRoute> candidates=new ArrayList<>();

    private Node node(Step point) { return nodes.computeIfAbsent(point,Node::new); }
    static boolean edge(Step from,Step to) {
        return Math.abs(from.x()-to.x())+Math.abs(from.z()-to.z())==1 && from.y()>=to.y();
    }
    static boolean continuous(List<Step> path) {
        for (int i=1;i<path.size();i++) if (!edge(path.get(i-1),path.get(i))) return false;
        return !path.isEmpty();
    }
    private void connect(List<Step> points) {
        Node prior=node(points.getFirst());
        for (int i=1;i<points.size();i++) {
            Node next=node(points.get(i));
            next.add(prior);
            prior=next;
        }
    }
    private void mark(Node n) {
        if (n!=null && !n.connected) {
            n.connected=true;
            pending.add(n);
        }
    }

    void add(RiverRoute route,IntBinaryOperator lakes) {
        if (route==null || route==RiverRoute.EMPTY || !continuous(route.path())) return;
        if (route.secondary()!=null) add(route.secondary(),lakes);
        Step end=route.receiver(), last=route.path().getLast(), inlet=route.inlet();
        if (end==null || !last.equals(end) && !edge(last,end)) return;
        WaterTerrain.Lake pool=null;
        for (var body:route.ponds()) {
            if (body.line()==end.y() && body.contains(end.x(),end.z())) { pool=body; break; }
        }
        if (pool==null && lakes.applyAsInt(end.x(),end.z())!=end.y()) return;
        if (inlet!=null && (!edge(inlet,route.path().getFirst()) || inlet.y()<=end.y() ||
                lakes.applyAsInt(inlet.x(),inlet.z())!=inlet.y())) return;
        if (!route.arms().isEmpty()) {
            var linked=new HashSet<>(route.path());
            for (var arm:route.arms()) {
                if (!continuous(arm) || !linked.contains(arm.getFirst())) return;
                Step mouth=arm.getLast();
                if (!linked.contains(mouth) && (end.y()!=62 || mouth.y()!=62 ||
                        lakes.applyAsInt(mouth.x(),mouth.z())!=62)) return;
                linked.addAll(arm);
            }
        }
        Node receiver=node(end);
        mark(receiver);
        connect(route.path());
        if (!last.equals(end)) receiver.add(node(last));
        for (var arm:route.arms()) {
            connect(arm);
            Step mouth=arm.getLast();
            if (mouth.y()==62 && lakes.applyAsInt(mouth.x(),mouth.z())==62) mark(node(mouth));
        }
        if (inlet!=null) node(route.path().getFirst()).add(node(inlet));
        candidates.add(route);
        if (pool!=null && route.onward()!=null) {
            var body=pool;
            add(route.onward(), (x,z)->body.contains(x,z) ? body.line() : lakes.applyAsInt(x,z));
        }
    }
    List<RiverRoute> resolve() {
        while (!pending.isEmpty()) {
            Node n=pending.removeFirst();
            mark(n.first);
            if (n.others!=null) for (Node source:n.others) mark(source);
        }
        candidates.removeIf(r->!node(r.path().getFirst()).connected ||
                r.arms().stream().anyMatch(a->!node(a.getLast()).connected));
        return candidates;
    }

    void join(HeightmapData tile,int left,int top,float resolution) {
        for (var n:nodes.values()) {
            if (!n.connected) continue;
            Step p=n.column;
            int x=p.x()-left,z=p.z()-top;
            if (x<0 || z<0 || x>=tile.width || z>=tile.height) continue;
            int y=tile.heightmap[z][x]<0 ? 62 : tile.water[z][x];
            if (y==0) continue;
            int high=n.highest();
            if (high > y + 1) tile.raiseFall(z, x, high);
            if (y!=p.y() || tile.heightmap[z][x]<0) continue;
            int floor=HeightConverter.convertAtResolution(tile.heightmap[z][x],resolution);
            int needed=floor-y+1;
            if (needed==1) tile.port(z,x);
            if (needed>=2 && needed<=4) tile.channel[z][x]=(byte)Math.max(needed,tile.channel[z][x]);
        }
    }
}
