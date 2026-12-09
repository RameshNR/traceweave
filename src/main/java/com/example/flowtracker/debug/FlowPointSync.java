package com.example.flowtracker.debug;

import com.example.flowtracker.code.FlowCapture;
import com.example.flowtracker.compat.FlowCompat;
import com.example.flowtracker.model.FlowEntry;
import com.example.flowtracker.model.FlowPointStore;
import com.example.flowtracker.model.FlowPointStore.Point;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.xdebugger.XDebuggerManager;
import com.intellij.xdebugger.XDebuggerUtil;
import com.intellij.xdebugger.breakpoints.XBreakpoint;
import com.intellij.xdebugger.breakpoints.XBreakpointManager;
import com.intellij.xdebugger.breakpoints.XLineBreakpoint;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Debugger Points and the debugger's own breakpoints, kept in step: every line breakpoint is a point (found when the
 * window opens and whenever one is added, removed or changed), a point's check box turns its breakpoint on or off,
 * and a point whose breakpoint was removed gets one again when it is turned on.
 */
public final class FlowPointSync {
    private FlowPointSync() {}

    private static XBreakpointManager manager(Project project) {
        return XDebuggerManager.getInstance(project).getBreakpointManager();
    }

    /** The debugger's line breakpoints. */
    public static List<XLineBreakpoint<?>> lineBreakpoints(Project project) {
        List<XLineBreakpoint<?>> out = new ArrayList<>();
        for (XBreakpoint<?> b : manager(project).getAllBreakpoints()) if (b instanceof XLineBreakpoint<?> l) out.add(l);
        return out;
    }

    /** The point's breakpoint, or null when it was removed. */
    public static @Nullable XLineBreakpoint<?> breakpointOf(Project project, Point p) {
        for (XLineBreakpoint<?> b : lineBreakpoints(project)) if (b.getFileUrl().equals(p.fileUrl) && b.getLine() + 1 == p.line) return b;
        return null;
    }

    /**
     * The debugger's line breakpoints as points: new ones are added (outside any group), the others take the
     * breakpoint's on / off. Points whose breakpoint is gone stay (shown as removed) until they are deleted or turned on.
     */
    public static void importFromIde(Project project) {
        FlowPointStore store = FlowPointStore.get(project);
        List<Point> added = new ArrayList<>();
        // the first time: the breakpoints the project already had go into one group (a sub-group per type), turned
        // off and in no flow, so they don't stop the debugger until the user turns them on or moves them into a flow
        boolean existing = store.firstRead();
        store.setFirstReadDone();
        String active = com.example.flowtracker.model.FlowStore.get(project).getActiveFlowName();
        for (XLineBreakpoint<?> b : lineBreakpoints(project)) {
            // the active flow's point at the line (another flow's point there is that flow's: not touched)
            Point p = existing ? store.at(b.getFileUrl(), b.getLine() + 1) : store.forLine(b.getFileUrl(), b.getLine() + 1, active);
            if (p != null) {
                if (p.parked) p.parked = false; // its breakpoint is back
                if (p.enabled != b.isEnabled()) store.setEnabled(p, b.isEnabled());
                continue;
            }
            p = new Point();
            p.fileUrl = b.getFileUrl();
            p.line = b.getLine() + 1;
            p.enabled = b.isEnabled();
            if (existing) {
                String type = b.getType().getTitle();
                p.group = FlowPointStore.EXISTING + com.example.flowtracker.model.FlowDebugStore.SEP
                        + (type == null || type.isBlank() ? "Line Breakpoints" : type.replace(com.example.flowtracker.model.FlowDebugStore.SEP, "-"));
                p.flow = "";
                p.enabled = false;
                if (b.isEnabled()) b.setEnabled(false);
            } else {
                p.flow = active; // the flow it was added in
                p.group = store.ensureActiveGroup(p.flow); // into the flow's active group (made when it has none)
            }
            describe(project, p);
            added.add(p);
        }
        store.addAll(added);
    }

    /**
     * Another flow is active: it gets its active group (the one it had, or a new one), and only its points' breakpoints
     * are on: the other flows' points are turned off (points of every flow stay as they are).
     */
    public static void flowSwitched(Project project, String flow) {
        FlowPointStore store = FlowPointStore.get(project);
        store.ensureActiveGroup(flow);
        // first the other flows' points leave the editor (their settings kept)...
        for (Point p : store.points()) {
            if (p.flow.isEmpty() || p.flow.equals(flow) || p.parked) continue;
            XLineBreakpoint<?> b = breakpointOf(project, p);
            if (b == null) continue; // removed by the user: stays removed
            boolean shared = store.forLine(p.fileUrl, p.line, flow) != null; // the line is the active flow's point too
            park(project, p, b, !shared);
        }
        // ...then the active flow's come back, on
        for (Point p : store.points()) {
            if (!p.flow.equals(flow)) continue;
            XLineBreakpoint<?> b = breakpointOf(project, p);
            if (p.parked) unpark(project, p);
            else if (b != null && (!b.isEnabled() || !p.enabled)) setEnabled(project, p, true);
        }
    }

    /** Takes a point's breakpoint out of the editor, keeping its settings to make it again. */
    static void park(Project project, Point p, XLineBreakpoint<?> b, boolean remove) {
        p.typeId = b.getType().getId();
        com.intellij.xdebugger.XExpression c = b.getConditionExpression();
        p.condition = c == null ? "" : c.getExpression();
        com.intellij.xdebugger.XExpression l = b.getLogExpressionObject();
        p.logExpression = l == null ? "" : l.getExpression();
        p.suspendPolicy = b.getSuspendPolicy().name();
        p.logMessage = b.isLogMessage();
        p.logStack = b.isLogStack();
        p.parked = true;
        FlowPointStore.get(project).setEnabled(p, false);
        if (remove) ApplicationManager.getApplication().runWriteAction(() -> manager(project).removeBreakpoint(b));
    }

    /** Makes a parked point's breakpoint again, on, with the settings it had. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void unpark(Project project, Point p) {
        p.parked = false;
        FlowPointStore store = FlowPointStore.get(project);
        VirtualFile file = fileOf(project, p);
        if (file == null) { store.setEnabled(p, true); return; }
        if (!p.fileUrl.equals(file.getUrl())) p.fileUrl = file.getUrl();
        if (breakpointOf(project, p) != null) { setEnabled(project, p, true); return; }
        com.intellij.xdebugger.breakpoints.XLineBreakpointType type = null;
        for (com.intellij.xdebugger.breakpoints.XBreakpointType<?, ?> t : com.intellij.xdebugger.breakpoints.XBreakpointType.EXTENSION_POINT_NAME.getExtensionList()) {
            if (t.getId().equals(p.typeId) && t instanceof com.intellij.xdebugger.breakpoints.XLineBreakpointType<?> lt) type = lt;
        }
        if (type == null) { // its type is unknown: a plain breakpoint at the line
            store.setEnabled(p, true);
            XDebuggerUtil.getInstance().toggleLineBreakpoint(project, file, p.line - 1);
            return;
        }
        com.intellij.xdebugger.breakpoints.XLineBreakpointType t = type;
        ApplicationManager.getApplication().runWriteAction(() -> {
            XLineBreakpoint<?> b = manager(project).addLineBreakpoint(t, p.fileUrl, p.line - 1, t.createBreakpointProperties(file, p.line - 1));
            XDebuggerUtil u = XDebuggerUtil.getInstance();
            if (!p.condition.isEmpty()) b.setConditionExpression(u.createExpression(p.condition, null, null, com.intellij.xdebugger.evaluation.EvaluationMode.EXPRESSION));
            if (!p.logExpression.isEmpty()) b.setLogExpressionObject(u.createExpression(p.logExpression, null, null, com.intellij.xdebugger.evaluation.EvaluationMode.EXPRESSION));
            try {
                if (!p.suspendPolicy.isEmpty()) b.setSuspendPolicy(com.intellij.xdebugger.breakpoints.SuspendPolicy.valueOf(p.suspendPolicy));
            } catch (IllegalArgumentException unknown) {
                // keep the default
            }
            b.setLogMessage(p.logMessage);
            b.setLogStack(p.logStack);
            b.setEnabled(true);
        });
        store.setEnabled(p, true);
    }

    /** The point's file name, path from the project, class and method. */
    static void describe(Project project, Point p) {
        VirtualFile file = fileOf(project, p);
        if (file == null) {
            p.fileName = p.fileUrl.substring(p.fileUrl.lastIndexOf('/') + 1);
            return;
        }
        p.fileName = file.getName();
        VirtualFile base = com.intellij.openapi.project.ProjectUtil.guessProjectDir(project);
        String rel = base == null ? null : VfsUtilCore.getRelativePath(file, base, '/');
        p.path = rel == null ? "" : rel;
        Document doc = FileDocumentManager.getInstance().getDocument(file);
        if (doc == null || p.line < 1 || p.line > doc.getLineCount()) return;
        FlowEntry e = FlowCompat.read(() -> FlowCapture.entryFor(project, doc, p.line - 1));
        if (e != null) {
            p.className = e.className == null ? "" : e.className;
            p.methodName = e.methodName == null ? "" : e.methodName;
        }
    }

    /** The point's file: by its URL, else by its path from the project (e.g. after Import on another machine). */
    public static @Nullable VirtualFile fileOf(Project project, Point p) {
        VirtualFile f = p.fileUrl.isEmpty() ? null : VirtualFileManager.getInstance().findFileByUrl(p.fileUrl);
        VirtualFile base = com.intellij.openapi.project.ProjectUtil.guessProjectDir(project);
        if (f == null && !p.path.isEmpty() && base != null) f = base.findFileByRelativePath(p.path);
        return f;
    }

    /** Turns a point on (its breakpoint on, made again when it was removed) or off (its breakpoint off). */
    public static void setEnabled(Project project, Point p, boolean on) {
        String active = com.example.flowtracker.model.FlowStore.get(project).getActiveFlowName();
        if (!p.flow.isEmpty() && !p.flow.equals(active)) { // another flow's point: its breakpoint waits for its flow
            FlowPointStore.get(project).setEnabled(p, on);
            return;
        }
        if (p.parked) {
            if (on) unpark(project, p); // turned on by hand: its breakpoint comes back with its settings
            return;
        }
        FlowPointStore.get(project).setEnabled(p, on);
        XLineBreakpoint<?> b = breakpointOf(project, p);
        if (b != null) {
            if (b.isEnabled() != on) b.setEnabled(on);
            return;
        }
        if (!on) return;
        VirtualFile file = fileOf(project, p);
        if (file == null) return;
        if (!p.fileUrl.equals(file.getUrl())) p.fileUrl = file.getUrl();
        XDebuggerUtil.getInstance().toggleLineBreakpoint(project, file, p.line - 1);
    }

    /** Takes points away, and their breakpoints too when asked. */
    public static void remove(Project project, List<Point> points, boolean breakpointsToo) {
        if (breakpointsToo) {
            List<XLineBreakpoint<?>> gone = new ArrayList<>();
            for (Point p : points) {
                XLineBreakpoint<?> b = breakpointOf(project, p);
                if (b != null) gone.add(b);
            }
            if (!gone.isEmpty()) {
                ApplicationManager.getApplication().runWriteAction(() -> {
                    for (XLineBreakpoint<?> b : gone) manager(project).removeBreakpoint(b);
                });
            }
        }
        FlowPointStore.get(project).remove(points);
    }

    /** A breakpoint at a line (made when there is none; nothing when there is one), then it is a point. */
    public static void addAt(Project project, VirtualFile file, int line0) {
        for (XLineBreakpoint<?> b : lineBreakpoints(project)) {
            if (b.getFileUrl().equals(file.getUrl()) && b.getLine() == line0) return;
        }
        XDebuggerUtil.getInstance().toggleLineBreakpoint(project, file, line0);
    }
}
