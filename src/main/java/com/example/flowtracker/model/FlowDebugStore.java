package com.example.flowtracker.model;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Debug values saved from the debugger (see {@link FlowSnapshot}), per project, in .idea/workspace.xml: newest
 * first, with their edits, and a Recycle Bin for deleted ones. Kept apart from the flows, so a value saved in
 * one flow can be compared with the same variable saved in another.
 */
@Service(Service.Level.PROJECT)
@State(name = "FlowTrackerDebugData", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class FlowDebugStore implements PersistentStateComponent<FlowDebugStore.State> {
    /** How many deleted values the Recycle Bin keeps. */
    static final int BIN_LIMIT = 200;

    public static class State {
        public List<FlowSnapshot> snapshots = new ArrayList<>();
        public List<FlowSnapshot> deleted = new ArrayList<>();
        /** Capture Data: "STOPS" (where the debugger stops) or "LINES" (every line it runs, stepping by itself). */
        public String captureMode = "STOPS";
        /** Capture Data: "ALL" (every variable of the frame) or "LINE" (only the variables used on the line). */
        public String captureScope = "ALL";
        /** How the list and the value are placed: "AUTO", "SIDE" (side by side) or "STACKED" (top and bottom). */
        public String layout = "AUTO";
        /** Names given to lines (flow|fileUrl|line → name), shown after the file, method and line. */
        public java.util.Map<String, String> lineNames = new java.util.HashMap<>();
        /**
         * Debug Data's own names of the flows (the Flow tab's flow name → the name shown here): renaming a flow in
         * one doesn't rename it in the other.
         */
        public java.util.Map<String, String> flowTitles = new java.util.HashMap<>();
        /** The groups made in Debug Data's list, in their order (a group stays while it is empty). */
        public List<GroupRef> groups = new ArrayList<>();
        /** Where new values go in a flow: a group's path ("Group 1/Sub"); none = outside the groups. */
        public java.util.Map<String, String> targets = new java.util.HashMap<>();
        /** The list's rows left open (flows, groups, lines), so a change doesn't open or close any. */
        public List<String> openRows = new ArrayList<>();
        /** The list shows every flow (on) or only the active one (off), like the Flow tab. */
        public boolean allFlows = true;
    }

    public boolean isAllFlows() {
        return state.allFlows;
    }

    public void setAllFlows(boolean all) {
        state.allFlows = all;
        fire();
    }

    /** Group paths: "Parent/Child" (a group inside a group). */
    public static final String SEP = "/";

    /** The group a path is in ("A/B" → "A"; "A" → ""). */
    public static String parentOf(String path) {
        int i = path == null ? -1 : path.lastIndexOf(SEP);
        return i < 0 ? "" : path.substring(0, i);
    }

    /** A path's own name ("A/B" → "B"). */
    public static String leafOf(String path) {
        int i = path == null ? -1 : path.lastIndexOf(SEP);
        return path == null ? "" : i < 0 ? path : path.substring(i + 1);
    }

    /** True when {@code path} is {@code group} or inside it. */
    public static boolean within(@Nullable String path, String group) {
        return path != null && !group.isEmpty() && (path.equals(group) || path.startsWith(group + SEP));
    }

    /** The rows left open in the list. */
    public java.util.Set<String> getOpenRows() {
        if (state.openRows == null) state.openRows = new ArrayList<>();
        return new java.util.LinkedHashSet<>(state.openRows);
    }

    /** Remembers the rows left open (no change event: the list is already as it should be). */
    public void setOpenRows(java.util.Collection<String> rows) {
        state.openRows = new ArrayList<>(rows);
    }

    /** The group new values go to in a flow ("" = none, or the group is gone). */
    public String getTarget(String flow) {
        String t = state.targets == null ? null : state.targets.get(flow);
        return t == null || !groups(flow).contains(t) ? "" : t;
    }

    /** New values of the flow go to this group ("" = outside the groups). */
    public void setTarget(String flow, String group) {
        if (state.targets == null) state.targets = new java.util.HashMap<>();
        if (group == null || group.isEmpty()) state.targets.remove(flow);
        else state.targets.put(flow, group);
        fire();
    }

    /** A group of saved values within a flow. Public non-final fields so IntelliJ can save it to XML. */
    public static class GroupRef {
        public String flow = "";
        public String name = "";

        public GroupRef() {}

        GroupRef(String flow, String name) {
            this.flow = flow;
            this.name = name;
        }
    }

    private List<GroupRef> groupRefs() {
        if (state.groups == null) state.groups = new ArrayList<>();
        return state.groups;
    }

    /** A flow's groups: the ones made (in their order), then any its values are in that wasn't made here (imported). */
    public List<String> groups(String flow) {
        List<String> out = new ArrayList<>();
        for (GroupRef g : groupRefs()) if (g.flow.equals(flow)) addWithParents(out, g.name);
        for (FlowSnapshot s : state.snapshots) {
            if (s.flowName.equals(flow) && s.group != null && !s.group.isEmpty()) addWithParents(out, s.group);
        }
        return out;
    }

    private static void addWithParents(List<String> out, String path) {
        if (path == null || path.isEmpty() || out.contains(path)) return;
        addWithParents(out, parentOf(path));
        if (!out.contains(path)) out.add(path);
    }

    /** Adds an (empty) group to a flow; false when it has one of that name. */
    public boolean addGroup(String flow, String name) {
        String n = name == null ? "" : name.strip();
        if (n.isEmpty() || groups(flow).contains(n)) return false;
        groupRefs().add(new GroupRef(flow, n));
        fire();
        return true;
    }

    /** Renames a group; its values (also in the Recycle Bin) go with it. */
    public void renameGroup(String flow, String old, String now) {
        String n = now == null ? "" : now.strip();
        if (n.isEmpty() || n.equals(old) || within(n, old)) return; // not into itself
        // the groups it was in stay (even when it was the only thing in them)
        for (String up = parentOf(old); !up.isEmpty(); up = parentOf(up)) {
            String keep = up;
            if (groupRefs().stream().noneMatch(g -> g.flow.equals(flow) && g.name.equals(keep))) groupRefs().add(new GroupRef(flow, keep));
        }
        boolean found = false;
        List<GroupRef> moved = new ArrayList<>();
        for (GroupRef g : groupRefs()) {
            if (!g.flow.equals(flow) || !within(g.name, old)) continue;
            g.name = n + g.name.substring(old.length());
            found = true;
            moved.add(g);
        }
        if (!found) groupRefs().add(new GroupRef(flow, n));
        // into a group that exists: the two become one (no name twice)
        java.util.Set<String> seen = new java.util.HashSet<>();
        groupRefs().removeIf(g -> g.flow.equals(flow) && !seen.add(g.name));
        for (List<FlowSnapshot> list : List.of(state.snapshots, state.deleted)) {
            for (FlowSnapshot s : list) if (s.flowName.equals(flow) && within(s.group, old)) s.group = n + s.group.substring(old.length());
        }
        if (state.targets != null && within(state.targets.get(flow), old)) state.targets.put(flow, n + state.targets.get(flow).substring(old.length()));
        fire();
    }

    /** Moves a group (with its sub-groups and values) into another group of the flow ("" = to the top). */
    public void moveGroupInto(String flow, String group, String into) {
        if (within(into, group)) return; // not into itself
        String now = into.isEmpty() ? leafOf(group) : into + SEP + leafOf(group);
        if (!now.equals(group)) renameGroup(flow, group, now);
    }

    /** Locks values (nothing in them can be changed) or unlocks them. */
    public void setLocked(List<FlowSnapshot> list, boolean locked) {
        for (FlowSnapshot s : list) s.locked = locked;
        fire();
    }

    /** The flows that have groups made in them. */
    public java.util.Set<String> groupFlows() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (GroupRef g : groupRefs()) out.add(g.flow);
        return out;
    }

    /**
     * A flow was deleted (or emptied): its groups, line names and Debug Data name go too, so a new flow that gets the
     * same name later starts empty.
     */
    public void forgetFlow(String flow) {
        boolean changed = groupRefs().removeIf(g -> g.flow.equals(flow));
        if (state.lineNames != null) changed |= state.lineNames.keySet().removeIf(k -> k.startsWith(flow + "|"));
        if (state.flowTitles != null) changed |= state.flowTitles.remove(flow) != null;
        if (changed) fire();
    }

    /** Takes a group away; its values stay in the flow, outside any group. */
    public void deleteGroup(String flow, String name) {
        String up = parentOf(name);
        groupRefs().removeIf(g -> g.flow.equals(flow) && g.name.equals(name));
        for (GroupRef g : groupRefs()) {
            if (g.flow.equals(flow) && within(g.name, name)) g.name = (up.isEmpty() ? "" : up + SEP) + g.name.substring(name.length() + 1);
        }
        for (List<FlowSnapshot> list : List.of(state.snapshots, state.deleted)) {
            for (FlowSnapshot s : list) {
                if (!s.flowName.equals(flow) || !within(s.group, name)) continue;
                s.group = s.group.equals(name) ? up : (up.isEmpty() ? "" : up + SEP) + s.group.substring(name.length() + 1);
            }
        }
        if (state.targets != null && name.equals(state.targets.get(flow))) state.targets.remove(flow);
        fire();
    }

    /** Takes a group and its sub-groups away (their values were deleted first; in the bin they keep no group). */
    public void deleteGroupTree(String flow, String name) {
        groupRefs().removeIf(g -> g.flow.equals(flow) && within(g.name, name));
        for (List<FlowSnapshot> list : List.of(state.snapshots, state.deleted)) {
            for (FlowSnapshot s : list) if (s.flowName.equals(flow) && within(s.group, name)) s.group = "";
        }
        if (state.targets != null && within(state.targets.get(flow), name)) state.targets.remove(flow);
        fire();
    }

    /** Moves a group one place up (-1) or down (1) among its flow's groups. */
    public void moveGroup(String flow, String name, int by) {
        List<String> order = groups(flow);
        List<String> siblings = order.stream().filter(g -> parentOf(g).equals(parentOf(name))).toList();
        int k = siblings.indexOf(name), m = k + by;
        if (k < 0 || m < 0 || m >= siblings.size()) return;
        int i = order.indexOf(name), j = order.indexOf(siblings.get(m));
        order.set(i, siblings.get(m));
        order.set(j, name);
        groupRefs().removeIf(g -> g.flow.equals(flow));
        for (String g : order) groupRefs().add(new GroupRef(flow, g));
        fire();
    }

    /**
     * Moves values (dragged in the list, or Move to Group) into a flow and a group ("" = none), before another value
     * when one is given (else they keep their places).
     */
    public void moveTo(List<FlowSnapshot> list, String flow, String group, @Nullable FlowSnapshot before) {
        String g = group == null ? "" : group.strip();
        if (!g.isEmpty() && !groups(flow).contains(g)) groupRefs().add(new GroupRef(flow, g));
        for (FlowSnapshot s : list) {
            s.flowName = flow;
            s.group = g;
        }
        if (before != null && !list.contains(before) && state.snapshots.contains(before)) {
            state.snapshots.removeAll(list);
            int at = state.snapshots.indexOf(before);
            state.snapshots.addAll(at, list);
        }
        fire();
    }

    /** The name Debug Data shows for a flow (its own, else the Flow tab's). */
    public String title(String flow) {
        return flow; // one name everywhere: the Flow tab's (renamed in any window, renamed in all)
    }

    /** Renames a flow in Debug Data only (the Flow tab keeps its name). */
    public void setTitle(String flow, String name) {
        if (state.flowTitles == null) state.flowTitles = new java.util.HashMap<>();
        if (name == null || name.isBlank() || name.strip().equals(flow)) state.flowTitles.remove(flow);
        else state.flowTitles.put(flow, name.strip());
        fire();
    }

    /**
     * The flow was renamed in the Flow tab: its values stay with it, and Debug Data keeps showing the name it had
     * here (the two aren't renamed together).
     */
    public void flowRenamedInFlowTab(String old, String now) {
        if (state.flowTitles != null) state.flowTitles.clear(); // no names of Debug Data's own any more
        if (state.targets != null && state.targets.containsKey(old)) state.targets.put(now, state.targets.remove(old));
        for (GroupRef g : groupRefs()) if (g.flow.equals(old)) g.flow = now;
        renameFlow(old, now);
        fire();
    }

    /** The key of a saved value's line within its flow (for its name). */
    public static String lineKey(FlowSnapshot s) {
        return s.flowName + "|" + s.fileUrl + "|" + s.line;
    }

    /** The key of a saved value's row: its line and its pass (each time a loop comes back to the line is a row). */
    public static String passKey(FlowSnapshot s) {
        return s.pass == null || s.pass.isEmpty() ? lineKey(s) : lineKey(s) + "#" + s.pass;
    }

    /**
     * The pass a newly saved value belongs to: the line's latest one, unless that already has this variable (the
     * debugger came back to the line, e.g. in a loop): then a new one. Other variables saved at the same stop join it.
     */
    /** The value saved last at this line in this flow (whatever its group), or null. */
    public @Nullable FlowSnapshot latestAt(FlowSnapshot s) {
        String key = lineKey(s);
        FlowSnapshot newest = null;
        for (FlowSnapshot x : state.snapshots) {
            if (x != s && lineKey(x).equals(key) && (newest == null || x.savedAt > newest.savedAt)) newest = x;
        }
        return newest;
    }

    private String passFor(FlowSnapshot s) {
        String key = lineKey(s), group = s.group == null ? "" : s.group;
        FlowSnapshot last = null; // the line's newest value in the same group
        for (FlowSnapshot x : state.snapshots) {
            if (x != s && lineKey(x).equals(key) && group.equals(x.group == null ? "" : x.group)
                    && (last == null || x.savedAt > last.savedAt)) last = x;
        }
        if (last == null) return UUID.randomUUID().toString();
        String latest = last.pass == null ? "" : last.pass;
        for (FlowSnapshot x : state.snapshots) {
            if (lineKey(x).equals(key) && latest.equals(x.pass == null ? "" : x.pass) && x.name.equals(s.name)) {
                return UUID.randomUUID().toString();
            }
        }
        return latest.isEmpty() ? UUID.randomUUID().toString() : latest;
    }

    /** The name given to a line ("" when none). */
    public String getLineName(String key) {
        String n = state.lineNames == null ? null : state.lineNames.get(key);
        return n == null ? "" : n;
    }

    public void setLineName(String key, String name) {
        if (state.lineNames == null) state.lineNames = new java.util.HashMap<>();
        if (name == null || name.isBlank()) state.lineNames.remove(key);
        else state.lineNames.put(key, name.strip());
        fire();
    }

    /** A flow was renamed: its values (also in the Recycle Bin) and its line names follow. */
    public void renameFlow(String old, String now) {
        boolean changed = false;
        for (List<FlowSnapshot> list : List.of(state.snapshots, state.deleted)) {
            for (FlowSnapshot s : list) {
                if (s.flowName.equals(old)) {
                    s.flowName = now;
                    changed = true;
                }
            }
        }
        if (state.lineNames != null) {
            java.util.Map<String, String> moved = new java.util.HashMap<>();
            state.lineNames.entrySet().removeIf(e -> {
                if (!e.getKey().startsWith(old + "|")) return false;
                moved.put(now + e.getKey().substring(old.length()), e.getValue());
                return true;
            });
            changed |= !moved.isEmpty();
            state.lineNames.putAll(moved);
        }
        for (GroupRef g : groupRefs()) {
            if (g.flow.equals(old)) {
                g.flow = now;
                changed = true;
            }
        }
        if (changed) fire();
    }

    /** Puts values into a flow (e.g. imported into the flow they were picked for). */
    public void moveToFlow(List<FlowSnapshot> list, String flow) {
        for (FlowSnapshot s : list) s.flowName = flow;
        fire();
    }

    /** True when Capture Data saves only the variables used on the line where the debugger is. */
    public boolean isCaptureLineOnly() {
        return "LINE".equals(state.captureScope);
    }

    public void setCaptureLineOnly(boolean lineOnly) {
        state.captureScope = lineOnly ? "LINE" : "ALL";
        fire();
    }

    public String getLayout() {
        return state.layout == null || state.layout.isEmpty() ? "AUTO" : state.layout;
    }

    public void setLayout(String layout) {
        state.layout = layout;
        fire();
    }

    /** True when Capture Data steps through every line by itself (false: it captures where the debugger stops). */
    public boolean isCaptureEveryLine() {
        return "LINES".equals(state.captureMode);
    }

    public void setCaptureEveryLine(boolean everyLine) {
        state.captureMode = everyLine ? "LINES" : "STOPS";
        fire();
    }

    private State state = new State();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static FlowDebugStore get(Project project) {
        return project.getService(FlowDebugStore.class);
    }

    /** Saved values, newest first. */
    public List<FlowSnapshot> getSnapshots() {
        return new ArrayList<>(state.snapshots);
    }

    /** The Recycle Bin, last deleted first. */
    public List<FlowSnapshot> getDeleted() {
        return new ArrayList<>(state.deleted);
    }

    public void add(FlowSnapshot s) {
        prepare(s);
        state.snapshots.add(0, s);
        fire();
    }

    /** Captured values (Capture Data): each placed as a value saved by hand is, then one change event. */
    public void addNew(List<FlowSnapshot> list) {
        if (list.isEmpty()) return;
        for (FlowSnapshot s : list) {
            prepare(s);
            state.snapshots.add(0, s);
        }
        fire();
    }

    /** A new value's id, time, group (the flow's chosen one, else its line's) and pass. */
    private void prepare(FlowSnapshot s) {
        if (s.id.isEmpty()) s.id = UUID.randomUUID().toString();
        if (s.savedAt == 0) s.savedAt = System.currentTimeMillis();
        if (s.pass == null || s.pass.isEmpty()) {
            String target = getTarget(s.flowName);
            if ((s.group == null || s.group.isEmpty()) && !target.isEmpty()) {
                s.group = target; // the group chosen for new values ("New Values Go Here")
            } else {
                // the line's latest row in the flow: the new value joins its group, and its pass unless the variable is in it
                FlowSnapshot latest = latestAt(s);
                if (latest != null && (s.group == null || s.group.isEmpty())) s.group = latest.group == null ? "" : latest.group;
            }
            s.pass = passFor(s);
        }
    }

    /** Adds imported values among the saved ones, in saving order (newest first). */
    public void addAll(List<FlowSnapshot> list) {
        if (list.isEmpty()) return;
        state.snapshots.addAll(list);
        state.snapshots.sort(Comparator.comparingLong((FlowSnapshot s) -> s.savedAt).reversed());
        fire();
    }

    /** Moves values to the Recycle Bin. */
    public void delete(List<FlowSnapshot> list) {
        if (list.isEmpty()) return;
        for (FlowSnapshot s : list) {
            if (!state.snapshots.remove(s)) continue;
            s.deletedAt = System.currentTimeMillis();
            state.deleted.add(0, s);
        }
        while (state.deleted.size() > BIN_LIMIT) state.deleted.remove(state.deleted.size() - 1);
        fire();
    }

    /** Takes values out of the Recycle Bin, back among the saved ones (in saving order). */
    public void restore(List<FlowSnapshot> list) {
        for (FlowSnapshot s : list) {
            if (!state.deleted.remove(s)) continue;
            s.deletedAt = 0;
            state.snapshots.add(s);
        }
        state.snapshots.sort(Comparator.comparingLong((FlowSnapshot s) -> s.savedAt).reversed());
        fire();
    }

    /** Deletes values from the Recycle Bin for good. */
    public void purge(List<FlowSnapshot> list) {
        if (state.deleted.removeAll(list)) fire();
    }

    /**
     * Changes a saved value by hand (e.g. to note what it should have been); the change is kept in the
     * snapshot's edit history.
     *
     * @param path child indexes from the root, see {@link #at}
     */
    public void editValue(FlowSnapshot s, String path, String newValue) {
        if (s.locked) return; // locked: not changed
        FlowValue v = at(s.value, path);
        if (v == null || v.value.equals(newValue)) return;
        keepOriginal(s);
        s.edits.add(new FlowValueEdit(path, label(s.value, path), v.value, newValue));
        v.value = newValue;
        syncEntry(s, path);
        fire();
    }

    /**
     * After a map entry's key or value changed: the entry's own text ("jaipur" -> 7, as the debugger shows it) says
     * the same, so the tree, the search and Compare all see the new key or value.
     */
    private static void syncEntry(FlowSnapshot s, String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0) return;
        FlowValue entry = at(s.value, path.substring(0, dot));
        if (entry == null || !FlowValueText.isMapEntry(entry)) return;
        int up = path.substring(0, dot).lastIndexOf('.');
        FlowValue map = at(s.value, up < 0 ? "" : path.substring(0, up));
        FlowValueText.fixEntryText(entry, map);
    }

    /** A list's or map's "size = 6" follows its children. */
    private static void syncSize(FlowValue container) {
        container.value = FlowValueText.sized(container.value, container.children.size());
    }

    /** Renames a field (a map key, a field name), kept in its history. */
    public void editName(FlowSnapshot s, String path, String newName) {
        if (s.locked) return; // locked: not changed
        FlowValue v = at(s.value, path);
        if (v == null || v.name.equals(newName) || newName.isBlank()) return;
        keepOriginal(s);
        FlowValueEdit e = new FlowValueEdit(path, label(s.value, path), v.name, newName);
        e.kind = "NAME";
        s.edits.add(e);
        v.name = newName;
        fire();
    }

    /** Adds a field under a value ("" = the saved value itself); returns its path. */
    public String addField(FlowSnapshot s, String parentPath, String name, String value) {
        FlowValue v = new FlowValue(name);
        v.value = value;
        return addField(s, parentPath, v);
    }

    /** Adds a field (with what is in it: a map entry, a list element, an object) under a value; returns its path. */
    public String addField(FlowSnapshot s, String parentPath, FlowValue v) {
        if (s.locked) return ""; // locked: not changed
        FlowValue parent = at(s.value, parentPath);
        if (parent == null) return "";
        keepOriginal(s);
        parent.children.add(v);
        syncSize(parent);
        String path = (parentPath.isEmpty() ? "" : parentPath + ".") + (parent.children.size() - 1);
        FlowValueEdit e = new FlowValueEdit(path, label(s.value, path), "", v.name + " = " + v.value);
        e.kind = "ADD";
        s.edits.add(e);
        fire();
        return path;
    }

    /** Removes a field (not the saved value itself), kept in the history so Revert can put it back. */
    public void removeField(FlowSnapshot s, String path) {
        if (s.locked) return; // locked: not changed
        if (path == null || path.isEmpty()) return;
        int dot = path.lastIndexOf('.');
        FlowValue parent = at(s.value, dot < 0 ? "" : path.substring(0, dot));
        FlowValue v = at(s.value, path);
        if (parent == null || v == null) return;
        keepOriginal(s);
        FlowValueEdit e = new FlowValueEdit(path, label(s.value, path), v.name + " = " + v.value, "(removed)");
        e.kind = "REMOVE";
        e.item = v.copy();
        parent.children.remove(v);
        syncSize(parent);
        s.edits.add(e);
        fire();
    }

    /** From the first change on, the data as it was saved is kept (for Reset). */
    private static void keepOriginal(FlowSnapshot s) {
        if (s.original == null) s.original = s.value.copy();
    }

    /**
     * Puts a whole new value in place (edited as JSON or text, or Reset), kept in the history with the value it
     * replaced, so Revert puts that back.
     * @param how e.g. "edited as JSON" or "reset to the saved data"
     */
    public void replaceValue(FlowSnapshot s, FlowValue value, String how) {
        if (s.locked) return; // locked: not changed
        if (FlowValueText.toText(value).equals(FlowValueText.toText(s.value))) return;
        keepOriginal(s);
        FlowValueEdit e = new FlowValueEdit("", s.value.name, "(the data before)", how);
        e.kind = "REPLACE";
        e.item = s.value.copy();
        value.name = s.value.name;
        s.value = value;
        s.edits.add(e);
        fire();
    }

    /** Reset: back to the data as it was saved (in the history too, so it can be reverted). */
    public void reset(FlowSnapshot s) {
        if (s.locked) return; // locked: not changed
        if (s.original == null) return;
        replaceValue(s, s.original.copy(), "reset to the saved data");
    }

    /** True when the value was changed since it was saved. */
    public static boolean isChanged(FlowSnapshot s) {
        return s.original != null && !FlowValueText.toText(s.original).equals(FlowValueText.toText(s.value));
    }

    /** Undoes an edit (as a new edit, so the history stays complete): the old value or name, or the field back or gone. */
    public void revert(FlowSnapshot s, FlowValueEdit edit) {
        if (s.locked) return; // locked: not changed
        switch (edit.kind == null ? "" : edit.kind) {
            case "REPLACE" -> {
                if (edit.item != null) replaceValue(s, edit.item.copy(), "reverted: " + edit.after);
            }
            case "NAME" -> editName(s, edit.path, edit.before);
            case "ADD" -> {
                FlowValue v = at(s.value, edit.path);
                if (v != null && edit.after.startsWith(v.name + " = ")) removeField(s, edit.path);
            }
            case "REMOVE" -> {
                if (edit.item == null) return;
                int dot = edit.path.lastIndexOf('.');
                String parentPath = dot < 0 ? "" : edit.path.substring(0, dot);
                FlowValue parent = at(s.value, parentPath);
                if (parent == null) return;
                int index;
                try {
                    index = Math.min(Integer.parseInt(edit.path.substring(dot + 1)), parent.children.size());
                } catch (NumberFormatException ex) {
                    index = parent.children.size();
                }
                parent.children.add(index, edit.item.copy());
                syncSize(parent);
                FlowValueEdit back = new FlowValueEdit(edit.path, label(s.value, edit.path), "(removed)", edit.before);
                back.kind = "ADD";
                s.edits.add(back);
                fire();
            }
            default -> editValue(s, edit.path, edit.before);
        }
    }

    /** Other saved values of the same variable at the same line (what Compare offers), newest first. */
    public List<FlowSnapshot> sameVariable(FlowSnapshot s) {
        List<FlowSnapshot> out = new ArrayList<>();
        for (FlowSnapshot o : state.snapshots) if (o != s && o.sameVariableAs(s)) out.add(o);
        return out;
    }

    /** The value at a path of child indexes ("0.3"; "" = the root), or null when there is none. */
    public static @Nullable FlowValue at(FlowValue root, String path) {
        FlowValue v = root;
        if (path == null || path.isEmpty()) return v;
        for (String part : path.split("\\.")) {
            int i;
            try {
                i = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return null;
            }
            if (i < 0 || i >= v.children.size()) return null;
            v = v.children.get(i);
        }
        return v;
    }

    /** The names along a path, for showing, e.g. "session › attributes › \"cart\"". */
    public static String label(FlowValue root, String path) {
        StringBuilder sb = new StringBuilder(root.name);
        FlowValue v = root;
        if (path == null || path.isEmpty()) return sb.toString();
        for (String part : path.split("\\.")) {
            int i = Integer.parseInt(part);
            if (i < 0 || i >= v.children.size()) break;
            v = v.children.get(i);
            sb.append(" › ").append(v.name);
        }
        return sb.toString();
    }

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
        fire();
    }
}
