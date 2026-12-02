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
        for (XLineBreakpoint<?> b : lineBreakpoints(project)) {
            Point p = store.at(b.getFileUrl(), b.getLine() + 1);
            if (p != null) {
                if (p.enabled != b.isEnabled()) store.setEnabled(p, b.isEnabled());
                continue;
            }
            p = new Point();
            p.fileUrl = b.getFileUrl();
            p.line = b.getLine() + 1;
            p.enabled = b.isEnabled();
            p.flow = com.example.flowtracker.model.FlowStore.get(project).getActiveFlowName(); // the flow it was added in
            p.group = store.getActiveGroup(); // into the active group
            describe(project, p);
            added.add(p);
        }
        store.addAll(added);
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
