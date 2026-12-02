package com.example.flowtracker.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Debugger Points: the debugger's line breakpoints, named, in groups (and sub-groups, "Group/Sub"), in an order of the
 * user's, each on or off, and each saying where values saved there go in Debug Data (a flow and a group of it).
 */
@Service(Service.Level.PROJECT)
@State(name = "TraceWeaveDebugPoints", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class FlowPointStore implements PersistentStateComponent<FlowPointStore.State> {

    /** A point: a line with a breakpoint. Public non-final fields so IntelliJ can save it to XML. */
    public static class Point {
        public String id = "";
        public String fileUrl = "";
        /** The file's path from the project's folder (to find it again on another machine, after Import). */
        public String path = "";
        public String fileName = "";
        /** 1-based line. */
        public int line;
        public String className = "";
        public String methodName = "";
        /** The user's name for it ("" = File.java:26). */
        public String name = "";
        /** Its group's path ("" = none). */
        public String group = "";
        public boolean enabled = true;
        /** Where values saved at this line go: a flow ("" = the active one, as usual) and a group of it. */
        public String targetFlow = "";
        public String targetGroup = "";
        /** The flow it belongs to (active when its breakpoint was added; "" = every flow). */
        public String flow = "";

        public Point() {}

        /** "BookingWorkflow.java:26". */
        public String where() {
            return fileName.isEmpty() ? "(no file)" : fileName + ":" + line;
        }

        /** Its name, else where it is. */
        public String title() {
            return name == null || name.isBlank() ? where() : name;
        }

        /** "BookingWorkflow.book()" ("" when unknown). */
        public String method() {
            if (methodName.isEmpty()) return className;
            return className.isEmpty() ? methodName : className + "." + methodName;
        }
    }

    public static class State {
        public List<Point> points = new ArrayList<>();
        /** The groups made (in their order; a group stays while it is empty). */
        public List<String> groups = new ArrayList<>();
        /** The rows left open in the window. */
        public List<String> openRows = new ArrayList<>();
        /** The window shows every flow's points (on) or only the active flow's (off). */
        public boolean allFlows = true;
        /** The group new points go into ("" = none). */
        public String activeGroup = "";
    }

    /** The group new points go into ("" = none, or it is gone). */
    public String getActiveGroup() {
        String g = state.activeGroup;
        return g == null || g.isEmpty() || !groups().contains(g) ? "" : g;
    }

    public void setActiveGroup(String group) {
        state.activeGroup = group == null ? "" : group;
        fire();
    }

    public boolean isAllFlows() {
        return state.allFlows;
    }

    public void setAllFlows(boolean all) {
        state.allFlows = all;
        fire();
    }

    /** A flow was renamed: its points (and the ones sending values to it) follow. */
    public void renameFlow(String old, String now) {
        boolean changed = false;
        for (Point p : state.points) {
            if (old.equals(p.flow)) { p.flow = now; changed = true; }
            if (old.equals(p.targetFlow)) { p.targetFlow = now; changed = true; }
        }
        if (changed) fire();
    }

    /** Points into another flow ("" = every flow). */
    public void setFlow(List<Point> list, String flow) {
        for (Point p : list) p.flow = flow == null ? "" : flow;
        fire();
    }

    private State state = new State();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static FlowPointStore get(Project project) {
        return project.getService(FlowPointStore.class);
    }

    // ---------- points ----------

    public List<Point> points() {
        return new ArrayList<>(state.points);
    }

    public @Nullable Point at(String fileUrl, int line) {
        for (Point p : state.points) if (p.fileUrl.equals(fileUrl) && p.line == line) return p;
        return null;
    }

    /** Adds a point (a breakpoint found in the IDE, or one made here). */
    public void add(Point p) {
        if (p.id == null || p.id.isEmpty()) p.id = UUID.randomUUID().toString();
        state.points.add(p);
        fire();
    }

    /** Adds several at once (one change event). */
    public void addAll(List<Point> list) {
        for (Point p : list) {
            if (p.id == null || p.id.isEmpty()) p.id = UUID.randomUUID().toString();
            state.points.add(p);
        }
        if (!list.isEmpty()) fire();
    }

    public void remove(List<Point> list) {
        if (state.points.removeAll(list)) fire();
    }

    /** A point's breakpoint is on or off (the window's check box, kept in step with the IDE's). */
    public void setEnabled(Point p, boolean on) {
        if (p.enabled == on) return;
        p.enabled = on;
        fire();
    }

    public void setName(Point p, String name) {
        p.name = name == null ? "" : name.strip();
        fire();
    }

    /** Where values saved at these points go (flow "" = the active flow, as usual). */
    public void setTarget(List<Point> list, String flow, String group) {
        for (Point p : list) {
            p.targetFlow = flow == null ? "" : flow;
            p.targetGroup = group == null ? "" : group;
        }
        fire();
    }

    /** Moves points into a group, before another point when one is given (else at its end). */
    public void moveTo(List<Point> list, String group, @Nullable Point before) {
        String g = group == null ? "" : group;
        if (!g.isEmpty()) addGroupQuietly(g);
        for (Point p : list) p.group = g;
        state.points.removeAll(list);
        int at = before != null && !list.contains(before) ? state.points.indexOf(before) : -1;
        if (at < 0) state.points.addAll(list);
        else state.points.addAll(at, list);
        fire();
    }

    /** One place up (-1) or down (1) among the points of its group. */
    public void movePoint(Point p, int by) {
        List<Point> same = state.points.stream().filter(x -> x.group.equals(p.group)).toList();
        int k = same.indexOf(p), m = k + by;
        if (k < 0 || m < 0 || m >= same.size()) return;
        int i = state.points.indexOf(p), j = state.points.indexOf(same.get(m));
        state.points.set(i, same.get(m));
        state.points.set(j, p);
        fire();
    }

    /** The points of a group (not its sub-groups') in A → Z order of their names. */
    public void sortByName(String group) {
        List<Point> same = new ArrayList<>(state.points.stream().filter(x -> x.group.equals(group)).toList());
        List<Integer> places = new ArrayList<>();
        for (int i = 0; i < state.points.size(); i++) if (state.points.get(i).group.equals(group)) places.add(i);
        same.sort(java.util.Comparator.comparing(x -> x.title().toLowerCase(java.util.Locale.ROOT)));
        for (int i = 0; i < places.size(); i++) state.points.set(places.get(i), same.get(i));
        fire();
    }

    // ---------- groups ("Group/Sub") ----------

    /** Every group, a group's parents before it. */
    public List<String> groups() {
        List<String> out = new ArrayList<>();
        for (String g : state.groups) addWithParents(out, g);
        for (Point p : state.points) addWithParents(out, p.group);
        return out;
    }

    private static void addWithParents(List<String> out, String path) {
        if (path == null || path.isEmpty() || out.contains(path)) return;
        addWithParents(out, FlowDebugStore.parentOf(path));
        if (!out.contains(path)) out.add(path);
    }

    private void addGroupQuietly(String path) {
        if (!state.groups.contains(path)) state.groups.add(path);
    }

    public boolean addGroup(String path) {
        if (path == null || path.isBlank() || groups().contains(path)) return false;
        state.groups.add(path);
        fire();
        return true;
    }

    /** Renames (or moves, by its path) a group with its sub-groups and points. */
    public void renameGroup(String old, String now) {
        if (now == null || now.isBlank() || now.equals(old) || FlowDebugStore.within(now, old)) return;
        for (String up = FlowDebugStore.parentOf(old); !up.isEmpty(); up = FlowDebugStore.parentOf(up)) {
            if (!state.groups.contains(up)) state.groups.add(up); // the groups it was in stay
        }
        List<String> g = new ArrayList<>();
        for (String x : state.groups) g.add(FlowDebugStore.within(x, old) ? now + x.substring(old.length()) : x);
        if (!g.contains(now)) g.add(now);
        state.groups = new ArrayList<>(new LinkedHashSet<>(g));
        for (Point p : state.points) if (FlowDebugStore.within(p.group, old)) p.group = now + p.group.substring(old.length());
        fire();
    }

    /** Moves a group into another one ("" = to the top). */
    public void moveGroupInto(String group, String into) {
        if (FlowDebugStore.within(into, group)) return;
        String now = into.isEmpty() ? FlowDebugStore.leafOf(group) : into + FlowDebugStore.SEP + FlowDebugStore.leafOf(group);
        if (!now.equals(group)) renameGroup(group, now);
    }

    /** Ungroup: the group goes; its points and sub-groups go up into the group it was in. */
    public void deleteGroup(String group) {
        String up = FlowDebugStore.parentOf(group);
        String base = up.isEmpty() ? "" : up + FlowDebugStore.SEP;
        List<String> g = new ArrayList<>();
        for (String x : state.groups) {
            if (x.equals(group)) continue;
            g.add(FlowDebugStore.within(x, group) ? base + x.substring(group.length() + 1) : x);
        }
        state.groups = g;
        for (Point p : state.points) {
            if (!FlowDebugStore.within(p.group, group)) continue;
            p.group = p.group.equals(group) ? up : base + p.group.substring(group.length() + 1);
        }
        fire();
    }

    /** Moves a group one place up (-1) or down (1) among the groups next to it. */
    public void moveGroup(String group, int by) {
        List<String> order = groups();
        List<String> siblings = order.stream().filter(x -> FlowDebugStore.parentOf(x).equals(FlowDebugStore.parentOf(group))).toList();
        int k = siblings.indexOf(group), m = k + by;
        if (k < 0 || m < 0 || m >= siblings.size()) return;
        int i = order.indexOf(group), j = order.indexOf(siblings.get(m));
        order.set(i, siblings.get(m));
        order.set(j, group);
        state.groups = order;
        fire();
    }

    // ---------- where saved values go ----------

    /**
     * A value saved at a point's line goes where the point says (its flow, its group); true when it was routed.
     * Values saved anywhere else are left as they are.
     */
    public boolean route(FlowSnapshot s) {
        Point p = at(s.fileUrl, s.line);
        if (p == null || p.targetFlow.isEmpty() && p.targetGroup.isEmpty()) return false;
        if (!p.targetFlow.isEmpty()) s.flowName = p.targetFlow;
        if (!p.targetGroup.isEmpty()) s.group = p.targetGroup;
        return true;
    }

    // ---------- the window's open rows ----------

    public Set<String> getOpenRows() {
        if (state.openRows == null) state.openRows = new ArrayList<>();
        return new LinkedHashSet<>(state.openRows);
    }

    public void setOpenRows(java.util.Collection<String> rows) {
        state.openRows = new ArrayList<>(rows);
    }

    // ---------- export / import ----------

    private static final String FORMAT = "traceweave-debug-points-1";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** The export file: its points (with groups, names, on/off and where their values go) and the empty groups. */
    private static final class File {
        String format;
        List<String> groups = new ArrayList<>();
        List<Point> points = new ArrayList<>();
    }

    public static String toJson(List<Point> points, List<String> groups) {
        File f = new File();
        f.format = FORMAT;
        f.points = points;
        f.groups = groups;
        return GSON.toJson(f);
    }

    /** The points in an export file (new ids; null when it isn't one). */
    public static @Nullable List<Point> fromJson(String json, List<String> groupsOut) {
        try {
            File f = GSON.fromJson(json, File.class);
            if (f == null || !FORMAT.equals(f.format) || f.points == null) return null;
            if (f.groups != null) groupsOut.addAll(f.groups);
            for (Point p : f.points) p.id = UUID.randomUUID().toString();
            return f.points;
        } catch (RuntimeException notOne) {
            return null;
        }
    }

    // ---------- state ----------

    public void addListener(Runnable r) { listeners.add(r); }

    public void removeListener(Runnable r) { listeners.remove(r); }

    private void fire() {
        for (Runnable r : listeners) r.run();
    }

    @Override
    public @NotNull State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State s) {
        state = s;
        if (state.points == null) state.points = new ArrayList<>();
        if (state.groups == null) state.groups = new ArrayList<>();
    }
}
