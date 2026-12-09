package com.example.flowtracker.ui;

import com.example.flowtracker.debug.FlowPointSync;
import com.example.flowtracker.model.FlowDebugStore;
import com.example.flowtracker.model.FlowPointStore;
import com.example.flowtracker.model.FlowPointStore.Point;
import com.example.flowtracker.model.FlowStore;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.CheckboxTree;
import com.intellij.ui.CheckedTreeNode;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.xdebugger.breakpoints.XBreakpoint;
import com.intellij.xdebugger.breakpoints.XBreakpointListener;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.DropMode;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTree;
import javax.swing.TransferHandler;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import java.awt.BorderLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Debugger Points: the debugger's line breakpoints in groups (and sub-groups) of the user's, named and in their order,
 * each turned on or off with its check box (the debugger stops only at the ones on), and each saying where the values
 * saved at its line go in Debug Data. Export and Import carry them (with their groups) to another project or machine.
 */
public final class FlowPointsPanel extends JPanel implements Disposable {
    public static final String TAB = "Debugger Points";

    private final Project project;
    private final FlowPointStore store;
    private final CheckboxTree tree;
    private final JBLabel status = new JBLabel();
    private final Runnable onChange = this::reloadLater;
    private boolean reloading, applying, reloadQueued;
    private final FlowStore flows;
    private final FlowButton flowsButton = new FlowButton("Flow", FlowTheme.ICON_FLOWS, FlowButton.Style.OUTLINE);
    private final Runnable flowsChanged = () -> ApplicationManager.getApplication().invokeLater(this::flowSwitched);
    private final java.util.function.BiConsumer<String, String> renamed = this::flowRenamed;
    /** The flow active when the window last looked (a switch turns its points on and the others' off). */
    private String shownFlow;
    /** All Flows: one setting for Debugger Points and Debug Data (turned on in one, it is on in the other). */
    private final FlowDebugStore debug;
    private final FlowButton allFlows = FlowButton.toggle(AllIcons.Actions.ShowAsTree,
            "<b>All Flows</b>: the points of every flow (off: only the active flow's, and points of no flow). The same in Debug Data",
            false, this::allFlowsTurned);
    private final Runnable debugChanged = () -> ApplicationManager.getApplication().invokeLater(this::allFlowsChanged);

    /** A group's row: its path. */
    private record GroupRow(String path) {}

    /** A file's row (By File on): the points of one file in a group or flow ("group" = that group's path). */
    private record FileRow(String flow, String group, String fileName) {}

    /** A flow's row (All Flows on): its groups and points under it ("" = the points of every flow). */
    private record FlowRow(String flow) {}

    public FlowPointsPanel(Project project) {
        super(new BorderLayout());
        this.project = project;
        this.store = FlowPointStore.get(project);
        this.flows = FlowStore.get(project);
        this.debug = FlowDebugStore.get(project);
        tree = new CheckboxTree(new Renderer(), new CheckedTreeNode(), new com.intellij.ui.CheckboxTreeBase.CheckPolicy(true, true, false, false)) {
            @Override
            protected void onNodeStateChanged(CheckedTreeNode node) {
                if (reloading) return;
                applyChecks(node);
            }
        };
        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.getEmptyText().setText("No debugger points yet");
        tree.getEmptyText().appendSecondaryText("Add a breakpoint in the editor (or + here): it shows up here",
                SimpleTextAttributes.GRAYED_ATTRIBUTES, null);
        tree.setToggleClickCount(0);
        tree.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() != 2 || !javax.swing.SwingUtilities.isLeftMouseButton(e)) return;
                TreePath p = tree.getPathForLocation(e.getX(), e.getY());
                if (p == null) return;
                Object o = ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
                if (o instanceof Point pt) goTo(pt);
                else if (tree.isExpanded(p)) tree.collapsePath(p);
                else tree.expandPath(p);
            }
        });
        tree.addTreeExpansionListener(new javax.swing.event.TreeExpansionListener() {
            @Override public void treeExpanded(javax.swing.event.TreeExpansionEvent e) { opened(e.getPath(), true); }
            @Override public void treeCollapsed(javax.swing.event.TreeExpansionEvent e) { opened(e.getPath(), false); }
        });
        tree.setDragEnabled(true);
        tree.setDropMode(DropMode.ON);
        tree.setTransferHandler(new Drop());
        com.intellij.ui.PopupHandler.installPopupMenu(tree, menu(), "TraceWeave.DebuggerPoints");
        key(java.awt.event.KeyEvent.VK_DELETE, 0, this::removeSelected);
        key(java.awt.event.KeyEvent.VK_F2, 0, this::renameSelected);
        int ctrl = java.awt.Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        key(java.awt.event.KeyEvent.VK_C, ctrl, this::copySelected);
        key(java.awt.event.KeyEvent.VK_V, ctrl, this::paste);
        key(java.awt.event.KeyEvent.VK_ENTER, 0, () -> {
            List<Point> p = pickedPoints();
            if (p.size() == 1) goTo(p.get(0));
        });

        FlowToolbar bar = new FlowToolbar();
        bar.addGroup(false, 1,
                button("Add at Caret", AllIcons.General.Add, "A breakpoint at the editor's caret line (it becomes a point here)", this::addAtCaret),
                button("Refresh", AllIcons.Actions.Refresh, "Read the debugger's breakpoints again", this::refreshFromIde));
        bar.addGroup(false, 1,
                button("New Group", AllIcons.Nodes.Folder, "A group for points (in the picked group: a sub-group)", this::newGroup),
                button("Store Data In…", FlowTheme.ICON_FLOWS, "Where values saved at the picked points go in Debug Data (a flow and a group)",
                        this::chooseTarget));
        bar.addGroup(false, 1,
                button("Remove", FlowTheme.ICON_DELETE, "Take the picked points (and groups) away; optionally their breakpoints too",
                        this::removeSelected));
        bar.addGroup(false, 1,
                button("Import", FlowTheme.ICON_IMPORT, "Points from a file exported here (their breakpoints are made)", this::importPoints),
                button("Export", FlowTheme.ICON_EXPORT, "The picked points (or all of them), with their groups, to a file", this::exportPoints));
        flowsButton.setToolTipText("The flow: new values go there (the same flow as in Flow and Debug Data); click to switch");
        flowsButton.addActionListener(e -> flowsMenu());
        showFlowName();
        flows.addListener(flowsChanged);
        flows.addRenameListener(renamed);
        JPanel flowRow = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
        flowRow.setOpaque(false);
        flowRow.add(flowsButton);
        allFlows.setOn(debug.isAllFlows());
        debug.addListener(debugChanged);
        flowRow.add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6)));
        flowRow.add(allFlows);
        flowRow.add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6)));
        flowRow.add(FlowButton.toggle(AllIcons.Actions.GroupByFile,
                "<b>By File</b>: each file's points under the file's name (off: the points one by one)", store.isByFile(), store::setByFile));
        flowRow.setBorder(JBUI.Borders.emptyBottom(6));
        JPanel top = new JPanel(new BorderLayout());
        top.add(flowRow, BorderLayout.NORTH);
        top.add(bar, BorderLayout.CENTER);
        top.setBorder(JBUI.Borders.empty(6, 6, 6, 6));
        top.setOpaque(false);
        JBScrollPane scroll = new JBScrollPane(tree);
        JComponent card = FlowCard.plain(FlowScroll.wheel(scroll));
        status.setForeground(UIUtil.getContextHelpForeground());
        status.setBorder(JBUI.Borders.empty(4, 8));
        add(top, BorderLayout.NORTH);
        add(card, BorderLayout.CENTER);
        add(status, BorderLayout.SOUTH);
        setBackground(FlowTheme.PANEL_BG);
        setBorder(JBUI.Borders.empty(4));

        store.addListener(onChange);
        // the debugger's breakpoints added, removed, turned on or off (here, in the editor or the Breakpoints dialog)
        project.getMessageBus().connect(this).subscribe(XBreakpointListener.TOPIC, new XBreakpointListener<XBreakpoint<?>>() {
            @Override public void breakpointAdded(@NotNull XBreakpoint<?> b) { syncLater(); }
            @Override public void breakpointRemoved(@NotNull XBreakpoint<?> b) { syncLater(); }
            @Override public void breakpointChanged(@NotNull XBreakpoint<?> b) { syncLater(); }
        });
        shownFlow = flows.getActiveFlowName();
        FlowPointSync.importFromIde(project);
        // the active flow's group (made when it has none), its points on and the other flows' off
        applying = true;
        try {
            FlowPointSync.flowSwitched(project, shownFlow);
        } finally {
            applying = false;
        }
        reload();
    }

    // ---------- the flow (shared with Flow and Debug Data) ----------

    private void flowSwitched() {
        showFlowName();
        String now = flows.getActiveFlowName();
        if (now.equals(shownFlow)) return;
        shownFlow = now;
        // another flow: its active group (or a new one), its points on and the other flows' off
        applying = true;
        try {
            FlowPointSync.flowSwitched(project, now);
        } finally {
            applying = false;
        }
        reloadLater();
    }

    /** All Flows was turned on or off here or in Debug Data. */
    private void allFlowsChanged() {
        if (project.isDisposed() || allFlows.isSelected() == debug.isAllFlows()) return;
        allFlows.setOn(debug.isAllFlows());
        reloadLater();
    }

    /** The flow a row is in: its flow row's (All Flows on), else the active flow. */
    private String flowAt(@Nullable DefaultMutableTreeNode n) {
        FlowRow f = n == null ? null : flowRowOf(n);
        return f != null && !f.flow().isEmpty() ? f.flow() : flows.getActiveFlowName();
    }

    private String pickedFlow() {
        TreePath p = tree.getSelectionPath();
        return flowAt(p == null ? null : (DefaultMutableTreeNode) p.getLastPathComponent());
    }

    private void flowRenamed(String old, String now) {
        store.renameFlow(old, now);
    }

    private void showFlowName() {
        String name = FlowDebugStore.get(project).title(flows.getActiveFlowName());
        flowsButton.setText(com.intellij.openapi.util.text.StringUtil.shortenTextWithEllipsis(name, 24, 0) + "  \u25be");
        flowsButton.revalidate();
        flowsButton.repaint();
    }

    private void flowsMenu() {
        FlowToolWindowFactory.showFlowMenu(project, flows, flowsButton, List.of()); // the same menu as in Flow and Debug Data
    }

    /** The flow a point belongs to: its own, else the one its values go to ("" = every flow). */
    private static String flowOf(Point p) {
        return !p.flow.isEmpty() ? p.flow : p.targetFlow;
    }

    // ---------- the list ----------

    private void syncLater() {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed() || applying) return;
            FlowPointSync.importFromIde(project);
            reloadLater();
        });
    }

    private void reloadLater() {
        if (reloadQueued) return;
        reloadQueued = true;
        ApplicationManager.getApplication().invokeLater(() -> {
            reloadQueued = false;
            if (!project.isDisposed()) reload();
        });
    }

    private void reload() {
        reloading = true;
        try {
            List<Object> picked = new ArrayList<>();
            TreePath[] sel = tree.getSelectionPaths();
            if (sel != null) for (TreePath p : sel) picked.add(key(((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject()));
            CheckedTreeNode root = new CheckedTreeNode();
            String active = flows.getActiveFlowName();
            List<CheckedTreeNode> boxes = new ArrayList<>();
            Map<String, CheckedTreeNode> files = new HashMap<>();
            if (debug.isAllFlows()) {
                // Flow › Groups › points: each flow's points under it, the points of every flow last
                List<String> names = new ArrayList<>(flows.getFlowNames());
                for (Point p : store.points()) if (!flowOf(p).isEmpty() && !names.contains(flowOf(p))) names.add(flowOf(p));
                names.add("");
                for (String flow : names) {
                    CheckedTreeNode fr = new CheckedTreeNode(new FlowRow(flow));
                    Map<String, CheckedTreeNode> made = new HashMap<>();
                    for (String g : store.groups()) { // the flow's groups (empty ones too); older groups of no flow: under every flow
                        String of = store.flowOfGroup(g);
                        if (of.equals(flow) && (!flow.isEmpty() || store.points().stream().noneMatch(x -> FlowDebugStore.within(x.group, g)))) {
                            groupNode(fr, g, made);
                        }
                    }
                    for (Point p : store.points()) {
                        if (!flowOf(p).equals(flow)) continue;
                        CheckedTreeNode n = new CheckedTreeNode(p);
                        n.setChecked(p.enabled);
                        place(p.group.isEmpty() ? fr : groupNode(fr, p.group, made), n, p, flow, files);
                    }
                    boxes.addAll(made.values());
                    if (fr.getChildCount() > 0 || flow.equals(active)) {
                        root.add(fr);
                        boxes.add(fr);
                    }
                }
            } else {
                Map<String, CheckedTreeNode> made = new HashMap<>();
                for (String g : store.groups()) { // the active flow's groups (and the ones of no flow)
                    String of = store.flowOfGroup(g);
                    if (of.isEmpty() || of.equals(active)) groupNode(root, g, made);
                }
                for (Point p : store.points()) {
                    String of = flowOf(p);
                    if (!of.isEmpty() && !of.equals(active)) continue; // All Flows off: this flow's points
                    CheckedTreeNode n = new CheckedTreeNode(p);
                    n.setChecked(p.enabled);
                    place(p.group.isEmpty() ? root : groupNode(root, p.group, made), n, p, active, files);
                }
                boxes.addAll(made.values());
            }
            boxes.addAll(files.values());
            // a group's (or flow's, or file's) box: on when every point in it is
            for (CheckedTreeNode g : boxes) g.setChecked(allOn(g));
            tree.setModel(new DefaultTreeModel(root));
            Set<String> open = store.getOpenRows();
            java.util.Enumeration<javax.swing.tree.TreeNode> rows = root.breadthFirstEnumeration();
            List<TreePath> toOpen = new ArrayList<>();
            while (rows.hasMoreElements()) {
                DefaultMutableTreeNode n = (DefaultMutableTreeNode) rows.nextElement();
                String k = rowKey(n);
                if (k != null && open.contains(k) || n.getUserObject() instanceof FileRow) toOpen.add(new TreePath(n.getPath()));
            }
            for (TreePath tp : toOpen) tree.expandPath(tp);
            List<TreePath> again = new ArrayList<>();
            java.util.Enumeration<javax.swing.tree.TreeNode> all = root.breadthFirstEnumeration();
            while (all.hasMoreElements()) {
                DefaultMutableTreeNode n = (DefaultMutableTreeNode) all.nextElement();
                if (n.getUserObject() != null && picked.contains(key(n.getUserObject()))) again.add(new TreePath(n.getPath()));
            }
            if (!again.isEmpty()) tree.setSelectionPaths(again.toArray(new TreePath[0]));
            int on = 0, gone = 0;
            for (Point p : store.points()) {
                if (p.enabled) on++;
                if (!p.parked && FlowPointSync.breakpointOf(project, p) == null) gone++;
            }
            int n = store.points().size();
            status.setText(n == 0 ? "Breakpoints you add in the editor show up here."
                    : n + (n == 1 ? " point" : " points") + " · " + on + " on" + (gone > 0 ? " · " + gone + " without a breakpoint (turn on to make it)" : "")
                    + " · double-click to open the line");
        } finally {
            reloading = false;
        }
    }

    /** A point into its group (or flow): By File on, under its file's row there (made the first time). */
    private void place(CheckedTreeNode parent, CheckedTreeNode n, Point p, String flow, Map<String, CheckedTreeNode> files) {
        if (!store.isByFile()) {
            parent.add(n);
            return;
        }
        String group = parent.getUserObject() instanceof GroupRow g ? g.path() : "";
        String k = flow + "|" + group + "|" + p.fileName;
        CheckedTreeNode file = files.get(k);
        if (file == null) {
            file = new CheckedTreeNode(new FileRow(flow, group, p.fileName));
            parent.add(file);
            files.put(k, file);
        }
        file.add(n);
    }

    private static boolean allOn(DefaultMutableTreeNode g) {
        boolean any = false;
        java.util.Enumeration<javax.swing.tree.TreeNode> all = g.depthFirstEnumeration();
        while (all.hasMoreElements()) {
            if (((DefaultMutableTreeNode) all.nextElement()).getUserObject() instanceof Point p) {
                any = true;
                if (!p.enabled) return false;
            }
        }
        return any;
    }

    private static Object key(Object o) {
        return o instanceof Point p ? p.id : o;
    }

    private static CheckedTreeNode groupNode(CheckedTreeNode root, String path, Map<String, CheckedTreeNode> made) {
        CheckedTreeNode there = made.get(path);
        if (there != null) return there;
        String up = FlowDebugStore.parentOf(path);
        CheckedTreeNode parent = up.isEmpty() ? root : groupNode(root, up, made);
        CheckedTreeNode n = new CheckedTreeNode(new GroupRow(path));
        // a group's rows come before the loose points
        int at = 0;
        while (at < parent.getChildCount() && ((DefaultMutableTreeNode) parent.getChildAt(at)).getUserObject() instanceof GroupRow) at++;
        parent.insert(n, at);
        made.put(path, n);
        return n;
    }

    private void opened(TreePath path, boolean open) {
        if (reloading) return;
        String key = rowKey((DefaultMutableTreeNode) path.getLastPathComponent());
        if (key == null) return;
        Set<String> rows = store.getOpenRows();
        if (open) rows.add(key);
        else rows.remove(key);
        store.setOpenRows(rows);
    }

    /** A flow's or group's row, for remembering it is open (a group under a flow: with its flow). */
    private static @Nullable String rowKey(DefaultMutableTreeNode n) {
        Object o = n.getUserObject();
        if (o instanceof FlowRow f) return "F|" + f.flow();
        if (!(o instanceof GroupRow g)) return null;
        FlowRow in = flowRowOf(n);
        return in == null ? g.path() : "F|" + in.flow() + "|" + g.path();
    }

    private static @Nullable FlowRow flowRowOf(DefaultMutableTreeNode n) {
        for (DefaultMutableTreeNode x = n; x != null; x = (DefaultMutableTreeNode) x.getParent()) {
            if (x.getUserObject() instanceof FlowRow f) return f;
        }
        return null;
    }

    /** A check box changed: its point (or every point of its group) on or off, the breakpoints with them. */
    private void applyChecks(CheckedTreeNode node) {
        if (node.getUserObject() instanceof Point p) { // one point: only it
            applying = true;
            try {
                if (p.enabled != node.isChecked()) FlowPointSync.setEnabled(project, p, node.isChecked());
            } finally {
                applying = false;
            }
            reloadLater();
            return;
        }
        applying = true;
        try {
            java.util.Enumeration<javax.swing.tree.TreeNode> all = node.depthFirstEnumeration();
            while (all.hasMoreElements()) {
                DefaultMutableTreeNode n = (DefaultMutableTreeNode) all.nextElement();
                if (n.getUserObject() instanceof Point p && p.enabled != node.isChecked()) FlowPointSync.setEnabled(project, p, node.isChecked());
            }
        } finally {
            applying = false;
        }
        reloadLater();
    }

    // ---------- picked rows ----------

    private List<Point> pickedPoints() {
        List<Point> out = new ArrayList<>();
        TreePath[] paths = tree.getSelectionPaths();
        if (paths == null) return out;
        for (TreePath p : paths) {
            java.util.Enumeration<javax.swing.tree.TreeNode> all = ((DefaultMutableTreeNode) p.getLastPathComponent()).depthFirstEnumeration();
            while (all.hasMoreElements()) {
                if (((DefaultMutableTreeNode) all.nextElement()).getUserObject() instanceof Point pt && !out.contains(pt)) out.add(pt);
            }
        }
        return out;
    }

    private @Nullable GroupRow pickedGroup() {
        TreePath p = tree.getSelectionPath();
        return p != null && ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof GroupRow g ? g : null;
    }

    private @Nullable FlowRow pickedFlowRow() {
        TreePath p = tree.getSelectionPath();
        return p != null && ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof FlowRow f ? f : null;
    }

    private @Nullable Point pickedPoint() {
        TreePath p = tree.getSelectionPath();
        return p != null && ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof Point pt ? pt : null;
    }

    // ---------- actions ----------

    private void goTo(Point p) {
        VirtualFile file = FlowPointSync.fileOf(project, p);
        if (file == null) {
            status.setText(p.where() + " isn't in this project.");
            return;
        }
        new OpenFileDescriptor(project, file, Math.max(0, p.line - 1), 0).navigate(true);
    }

    private void refreshFromIde() {
        FlowPointSync.importFromIde(project);
        reload();
        status.setText(status.getText() + " · read again");
    }

    private void addAtCaret() {
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        VirtualFile file = editor == null ? null : com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(editor.getDocument());
        if (editor == null || file == null) {
            status.setText("Open a file and put the caret on a line first.");
            return;
        }
        int line0 = editor.getCaretModel().getLogicalPosition().line;
        FlowPointSync.addAt(project, file, line0);
        // the new breakpoint becomes a point (the listener reads it), in the picked group when one is picked
        GroupRow g = pickedGroup();
        if (g != null) {
            ApplicationManager.getApplication().invokeLater(() -> {
                FlowPointSync.importFromIde(project);
                Point p = store.forLine(file.getUrl(), line0 + 1, flows.getActiveFlowName());
                if (p != null) store.moveTo(List.of(p), g.path(), null);
            });
        }
    }

    private void newGroup() {
        GroupRow in = pickedGroup();
        String parent = in == null ? "" : in.path();
        String name = Messages.showInputDialog(project, "Name of the new group" + (parent.isEmpty() ? "" : " in “" + FlowDebugStore.leafOf(parent) + "”") + ":",
                parent.isEmpty() ? "New Group" : "New Sub-Group", null, uniqueGroup(parent), null);
        if (name == null || name.isBlank()) return;
        String leaf = name.strip().replace(FlowDebugStore.SEP, "-");
        String path = parent.isEmpty() ? leaf : parent + FlowDebugStore.SEP + leaf;
        List<Point> picked = pickedPoints();
        String flow = pickedFlow();
        store.addGroup(path);
        store.setGroupFlow(path, flow);
        if (in == null && !picked.isEmpty()) store.moveTo(picked, path, null);
        Set<String> rows = store.getOpenRows();
        if (!parent.isEmpty()) rows.add(parent);
        rows.add(path);
        store.setOpenRows(rows);
        reload();
    }

    private String uniqueGroup(String parent) {
        List<String> have = store.groups();
        String base = parent.isEmpty() ? "" : parent + FlowDebugStore.SEP;
        for (int i = 1; ; i++) if (!have.contains(base + "Group " + i)) return "Group " + i;
    }

    private void renameSelected() {
        GroupRow g = pickedGroup();
        if (g != null) {
            String leaf = FlowDebugStore.leafOf(g.path());
            String now = Messages.showInputDialog(project, "New name of the group “" + leaf + "”:", "Rename Group", null, leaf, null);
            if (now == null || now.isBlank()) return;
            String up = FlowDebugStore.parentOf(g.path());
            String clean = now.strip().replace(FlowDebugStore.SEP, "-");
            store.renameGroup(g.path(), up.isEmpty() ? clean : up + FlowDebugStore.SEP + clean);
            return;
        }
        Point p = pickedPoint();
        if (p == null) return;
        String now = Messages.showInputDialog(project, "A name for " + p.where() + " (empty: its file and line):", "Name the Point", null, p.name, null);
        if (now != null) store.setName(p, now);
    }

    /** Where values saved at the picked points go: the active flow (as usual), a flow, or a group of a flow. */
    private void chooseTarget() {
        List<Point> picked = pickedPoints();
        if (picked.isEmpty()) {
            status.setText("Pick points (or a group of them) first.");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<String[]> targets = new ArrayList<>();
        labels.add("The active flow (as usual)");
        targets.add(new String[]{"", ""});
        FlowDebugStore debug = FlowDebugStore.get(project);
        for (String flow : FlowStore.get(project).getFlowNames()) {
            labels.add(debug.title(flow));
            targets.add(new String[]{flow, ""});
            for (String g : debug.groups(flow)) {
                labels.add(debug.title(flow) + "  ›  " + g.replace(FlowDebugStore.SEP, "  ›  "));
                targets.add(new String[]{flow, g});
            }
        }
        Point first = picked.get(0);
        int now = 0;
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i)[0].equals(first.targetFlow) && targets.get(i)[1].equals(first.targetGroup)) now = i;
        }
        int chosen = now;
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance().createPopupChooserBuilder(labels)
                .setTitle("Store data saved at " + (picked.size() == 1 ? first.title() : picked.size() + " points") + " in")
                .setSelectedValue(labels.get(chosen), true)
                .setRenderer(new com.intellij.ui.ColoredListCellRenderer<String>() {
                    @Override protected void customizeCellRenderer(@NotNull javax.swing.JList<? extends String> l, String text, int i,
                                                                   boolean sel, boolean focus) {
                        setIcon(i == chosen ? AllIcons.Actions.Checked : i == 0 ? FlowTheme.ICON_FLOWS
                                : targets.get(i)[1].isEmpty() ? FlowTheme.ICON_FLOWS : AllIcons.Nodes.Folder);
                        append(text, i == chosen ? SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES : SimpleTextAttributes.REGULAR_ATTRIBUTES);
                    }
                })
                .setItemChosenCallback(label -> {
                    int at = labels.indexOf(label);
                    if (at < 0) return;
                    store.setTarget(picked, targets.get(at)[0], targets.get(at)[1]);
                    status.setText("Values saved at " + (picked.size() == 1 ? first.title() : picked.size() + " points") + " go to " + label + ".");
                })
                .createPopup().showInCenterOf(tree);
    }

    private void removeSelected() {
        GroupRow g = pickedGroup();
        List<Point> picked = pickedPoints();
        if (g != null && picked.isEmpty()) { // an empty group
            store.deleteGroup(g.path());
            return;
        }
        if (picked.isEmpty()) return;
        int answer = Messages.showYesNoCancelDialog(project, "Remove " + (picked.size() == 1 ? picked.get(0).title() : picked.size() + " points")
                        + " from Debugger Points. Remove their breakpoints from the debugger too?", "Remove Points",
                "Points and Breakpoints", "Points Only", "Cancel", Messages.getQuestionIcon());
        if (answer == Messages.CANCEL) return;
        applying = true;
        try {
            FlowPointSync.remove(project, picked, answer == Messages.YES);
        } finally {
            applying = false;
        }
        if (g != null) store.deleteGroup(g.path());
        status.setText("Removed " + picked.size() + (picked.size() == 1 ? " point" : " points") + (answer == Messages.YES ? " and their breakpoints." : "."));
    }

    private void exportPoints() {
        List<Point> picked = pickedPoints();
        List<Point> points = picked.isEmpty() ? store.points() : picked;
        if (points.isEmpty()) {
            status.setText("Nothing to export yet.");
            return;
        }
        List<String> groups = new ArrayList<>();
        for (String g : store.groups()) {
            if (picked.isEmpty() || points.stream().anyMatch(p -> FlowDebugStore.within(p.group, g))) groups.add(g);
        }
        com.intellij.openapi.vfs.VirtualFileWrapper target = com.intellij.openapi.fileChooser.FileChooserFactory.getInstance()
                .createSaveFileDialog(com.example.flowtracker.compat.FlowCompat.saverDescriptor("Export Debugger Points",
                        "Save the points (with their groups) to a file", "json"), project)
                .save(project.getName() + "-debugger-points.json");
        if (target == null) return;
        try {
            java.nio.file.Files.writeString(target.getFile().toPath(), FlowPointStore.toJson(points, groups), java.nio.charset.StandardCharsets.UTF_8);
            status.setText("Exported " + points.size() + (points.size() == 1 ? " point" : " points") + " to " + target.getFile().getName() + ".");
        } catch (java.io.IOException e) {
            Messages.showErrorDialog(this, "Couldn't write the file: " + e.getMessage(), "Export Debugger Points");
        }
    }

    private void importPoints() {
        VirtualFile file = com.intellij.openapi.fileChooser.FileChooser.chooseFile(
                com.intellij.openapi.fileChooser.FileChooserDescriptorFactory.createSingleFileDescriptor("json")
                        .withTitle("Import Debugger Points").withDescription("A file exported from Debugger Points"), project, null);
        if (file == null) return;
        List<String> groups = new ArrayList<>();
        List<Point> points;
        try {
            points = FlowPointStore.fromJson(new String(file.contentsToByteArray(), file.getCharset()), groups);
        } catch (java.io.IOException e) {
            points = null;
        }
        if (points == null) {
            Messages.showErrorDialog(this, file.getName() + " isn't a file exported from Debugger Points.", "Import Debugger Points");
            return;
        }
        for (String g : groups) store.addGroup(g);
        List<Point> added = new ArrayList<>();
        int missing = 0;
        for (Point p : points) {
            VirtualFile f = FlowPointSync.fileOf(project, p);
            if (f != null) p.fileUrl = f.getUrl();
            else missing++;
            Point there = store.at(p.fileUrl, p.line, p.flow);
            if (there != null) { // the same line is a point of that flow already: it takes the file's group, name and where values go
                store.moveTo(List.of(there), p.group, null);
                if (!p.name.isBlank()) store.setName(there, p.name);
                store.setTarget(List.of(there), p.targetFlow, p.targetGroup);
                continue;
            }
            added.add(p);
        }
        store.addAll(added);
        applying = true;
        try {
            for (Point p : added) if (p.enabled && FlowPointSync.fileOf(project, p) != null) FlowPointSync.setEnabled(project, p, true);
        } finally {
            applying = false;
        }
        reload();
        status.setText("Imported " + points.size() + (points.size() == 1 ? " point" : " points")
                + (missing > 0 ? " (" + missing + " in files this project doesn't have)." : "."));
    }

    // ---------- copy and paste ----------

    /**
     * Copies the picked points (a picked group: its points, with its sub-groups) to the clipboard, in the Export
     * file's form: paste them in another group or flow, or in another project.
     */
    private void copySelected() {
        List<Point> picked = pickedPoints();
        if (picked.isEmpty()) {
            status.setText("Pick points (or a group) to copy.");
            return;
        }
        GroupRow g = pickedGroup();
        List<Point> copies = new ArrayList<>();
        java.util.Set<String> groups = new java.util.LinkedHashSet<>();
        for (Point p : picked) {
            Point c = copyOf(p);
            // in a picked group: its place under the group (the group too); else no group (they take the paste's)
            c.group = g != null && FlowDebugStore.within(p.group, g.path())
                    ? FlowDebugStore.leafOf(g.path()) + p.group.substring(g.path().length()) : "";
            if (!c.group.isEmpty()) groups.add(c.group);
            copies.add(c);
        }
        if (g != null) groups.add(FlowDebugStore.leafOf(g.path()));
        com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(
                new java.awt.datatransfer.StringSelection(FlowPointStore.toJson(copies, new ArrayList<>(groups))));
        status.setText("Copied " + (g != null ? "the group " + FlowDebugStore.leafOf(g.path()) + " (" + copies.size() + (copies.size() == 1 ? " point)" : " points)")
                : copies.size() + (copies.size() == 1 ? " point" : " points")) + ": paste into a group or flow (Ctrl+V).");
    }

    private static Point copyOf(Point p) {
        Point c = new Point();
        c.fileUrl = p.fileUrl; c.path = p.path; c.fileName = p.fileName; c.line = p.line;
        c.className = p.className; c.methodName = p.methodName; c.name = p.name; c.group = p.group;
        c.enabled = p.enabled; c.targetFlow = p.targetFlow; c.targetGroup = p.targetGroup; c.flow = p.flow;
        c.typeId = p.typeId; c.condition = p.condition; c.logExpression = p.logExpression; c.suspendPolicy = p.suspendPolicy;
        c.logMessage = p.logMessage; c.logStack = p.logStack;
        return c;
    }

    /**
     * Pastes copied points into the picked group (else the flow's active group) of the picked flow (else the active
     * one). A line that is a point already moves there (a line has one breakpoint).
     */
    private void paste() {
        String text;
        try {
            Object o = com.intellij.openapi.ide.CopyPasteManager.getInstance().getContents(java.awt.datatransfer.DataFlavor.stringFlavor);
            text = o instanceof String t ? t : null;
        } catch (RuntimeException e) {
            text = null;
        }
        List<String> groups = new ArrayList<>();
        List<Point> points = text == null ? null : FlowPointStore.fromJson(text, groups);
        if (points == null || points.isEmpty()) {
            status.setText("The clipboard has no copied debugger points.");
            return;
        }
        String flow = pickedFlow();
        GroupRow picked = pickedGroup();
        Point pickedPt = pickedPoint();
        String into = picked != null ? picked.path() : pickedPt != null && !pickedPt.group.isEmpty() ? pickedPt.group : store.ensureActiveGroup(flow);
        String base = into.isEmpty() ? "" : into + FlowDebugStore.SEP;
        for (String g : groups) {
            String path = base + g;
            store.addGroup(path);
            store.setGroupFlow(path, flow);
        }
        List<Point> added = new ArrayList<>();
        int moved = 0;
        for (Point p : points) {
            VirtualFile f = FlowPointSync.fileOf(project, p);
            if (f != null) p.fileUrl = f.getUrl();
            p.flow = flow;
            p.group = p.group.isEmpty() ? into : base + p.group;
            Point there = store.at(p.fileUrl, p.line, flow);
            if (there != null) { // a point of that flow already: it moves to the paste's group
                store.moveTo(List.of(there), p.group, null);
                if (there.name.isBlank() && !p.name.isBlank()) store.setName(there, p.name);
                moved++;
                continue;
            }
            added.add(p);
        }
        store.addAll(added);
        applying = true;
        try {
            // only the active flow's points are on: pasted into another flow, they wait (off) until it is active
            boolean activeFlow = flow.equals(flows.getActiveFlowName());
            for (Point p : added) {
                if (!activeFlow) { p.parked = true; store.setEnabled(p, false); } // made in the editor when its flow is active
                else if (p.enabled && FlowPointSync.fileOf(project, p) != null) FlowPointSync.setEnabled(project, p, true);
            }
        } finally {
            applying = false;
        }
        Set<String> rows = store.getOpenRows();
        if (!into.isEmpty()) rows.add(into);
        store.setOpenRows(rows);
        reload();
        status.setText("Pasted " + points.size() + (points.size() == 1 ? " point" : " points") + " into "
                + (into.isEmpty() ? FlowDebugStore.get(project).title(flow) : FlowDebugStore.leafOf(into))
                + (moved > 0 ? " (" + moved + " were points here already: moved)" : "") + ".");
    }

    private void moveSelected(int by) {
        GroupRow g = pickedGroup();
        if (g != null) {
            store.moveGroup(g.path(), by);
            return;
        }
        Point p = pickedPoint();
        if (p != null) store.movePoint(p, by);
    }

    private void moveToGroup() {
        List<Point> picked = pickedPoints();
        if (picked.isEmpty()) return;
        List<String> names = new ArrayList<>(store.groups());
        String none = "(no group)";
        names.add(0, none);
        String chosen = Messages.showEditableChooseDialog("Group for " + (picked.size() == 1 ? picked.get(0).title() : picked.size() + " points")
                        + " (pick one, or type a new one; Group/Sub for a sub-group):", "Move to Group", null, names.toArray(new String[0]),
                picked.get(0).group.isEmpty() ? none : picked.get(0).group, null);
        if (chosen == null) return;
        store.moveTo(picked, chosen.equals(none) ? "" : chosen.strip(), null);
    }

    // ---------- menu, keys, buttons ----------

    private DefaultActionGroup menu() {
        DefaultActionGroup g = new DefaultActionGroup();
        java.util.function.BooleanSupplier point = () -> pickedPoint() != null;
        java.util.function.BooleanSupplier group = () -> pickedGroup() != null;
        java.util.function.BooleanSupplier any = () -> !pickedPoints().isEmpty();
        g.add(item("Go to Line", AllIcons.Actions.EditSource, () -> { Point p = pickedPoint(); if (p != null) goTo(p); }, point));
        g.add(item("Set as Active Flow", FlowTheme.ICON_FLOWS, () -> {
            FlowRow f = pickedFlowRow();
            int i = f == null ? -1 : flows.getFlowNames().indexOf(f.flow());
            if (i >= 0) flows.switchFlow(i);
        }, () -> pickedFlowRow() != null && !pickedFlowRow().flow().isEmpty() && !pickedFlowRow().flow().equals(flows.getActiveFlowName())));
        g.add(item("Set as Active Group", FlowTheme.ICON_FLOWS, () -> {
            GroupRow r = pickedGroup();
            if (r != null) store.setActiveGroup(pickedFlow(), r.path());
        }, () -> pickedGroup() != null && !pickedGroup().path().equals(store.getActiveGroup(pickedFlow()))));
        g.addSeparator();
        g.add(item("Copy  (Ctrl+C)", AllIcons.Actions.Copy, this::copySelected, any));
        g.add(item("Paste  (Ctrl+V)", AllIcons.Actions.MenuPaste, this::paste, () -> true));
        g.add(item("Rename…  (F2)", AllIcons.Actions.Edit, this::renameSelected, () -> point.getAsBoolean() || group.getAsBoolean()));
        g.add(item("Store Data In…", FlowTheme.ICON_FLOWS, this::chooseTarget, any));
        g.add(item("Store Data in the Active Flow", null, () -> store.setTarget(pickedPoints(), "", ""), any));
        g.add(item("Belongs to the Active Flow", FlowTheme.ICON_FLOWS, () -> store.setFlow(pickedPoints(), flows.getActiveFlowName()), any));
        g.add(item("Belongs to Every Flow", null, () -> store.setFlow(pickedPoints(), ""), any));
        g.addSeparator();
        g.add(item("Turn On", AllIcons.Debugger.Db_set_breakpoint, () -> setPicked(true), any));
        g.add(item("Turn Off", AllIcons.Debugger.Db_disabled_breakpoint, () -> setPicked(false), any));
        g.addSeparator();
        g.add(item("New Group…", AllIcons.Nodes.Folder, () -> { tree.clearSelection(); newGroup(); }, () -> true));
        g.add(item("New Sub-Group…", AllIcons.Nodes.Folder, this::newGroup, group));
        g.add(item("Move to Group…", AllIcons.Actions.Forward, this::moveToGroup, any));
        g.add(item("Move Up", AllIcons.Actions.MoveUp, () -> moveSelected(-1), () -> point.getAsBoolean() || group.getAsBoolean()));
        g.add(item("Move Down", AllIcons.Actions.MoveDown, () -> moveSelected(1), () -> point.getAsBoolean() || group.getAsBoolean()));
        g.add(item("Sort Points by Name", AllIcons.ObjectBrowser.Sorted, () -> {
            GroupRow r = pickedGroup();
            Point p = pickedPoint();
            store.sortByName(r != null ? r.path() : p != null ? p.group : "");
        }, () -> true));
        g.add(item("Ungroup (Points Stay)", AllIcons.Actions.Unselectall, () -> { GroupRow r = pickedGroup(); if (r != null) store.deleteGroup(r.path()); }, group));
        g.addSeparator();
        g.add(item("Remove…  (Delete)", FlowTheme.ICON_DELETE, this::removeSelected, () -> any.getAsBoolean() || group.getAsBoolean()));
        g.addSeparator();
        g.add(item("Export…", FlowTheme.ICON_EXPORT, this::exportPoints, () -> !store.points().isEmpty()));
        g.add(item("Import…", FlowTheme.ICON_IMPORT, this::importPoints, () -> true));
        return g;
    }

    private void setPicked(boolean on) {
        applying = true;
        try {
            for (Point p : pickedPoints()) FlowPointSync.setEnabled(project, p, on);
        } finally {
            applying = false;
        }
        reload();
    }

    private static AnAction item(String text, @Nullable javax.swing.Icon icon, Runnable run, java.util.function.BooleanSupplier enabled) {
        return new AnAction(text, null, icon) {
            @Override public void actionPerformed(@NotNull AnActionEvent e) { run.run(); }
            @Override public void update(@NotNull AnActionEvent e) { e.getPresentation().setEnabled(enabled.getAsBoolean()); }
            @Override public @NotNull ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.EDT; }
        };
    }

    private void key(int code, int modifiers, Runnable run) {
        AnAction a = com.intellij.openapi.project.DumbAwareAction.create(e -> run.run());
        a.registerCustomShortcutSet(new com.intellij.openapi.actionSystem.CustomShortcutSet(javax.swing.KeyStroke.getKeyStroke(code, modifiers)), tree, this);
    }

    private static FlowButton button(String text, javax.swing.Icon icon, String tip, Runnable run) {
        FlowButton b = new FlowButton(text, icon, FlowButton.Style.OUTLINE);
        b.setToolTipText(tip);
        b.addActionListener(e -> run.run());
        return b;
    }

    // ---------- drag and drop: points and groups into a group (or before a point) ----------

    private final class Drop extends TransferHandler {
        private final java.awt.datatransfer.DataFlavor flavor = new java.awt.datatransfer.DataFlavor(List.class, "TraceWeave points");
        private List<Point> dragging = List.of();
        private @Nullable GroupRow draggingGroup;

        @Override public int getSourceActions(JComponent c) { return MOVE; }

        @Override
        protected java.awt.datatransfer.Transferable createTransferable(JComponent c) {
            draggingGroup = pickedGroup();
            dragging = draggingGroup != null ? List.of() : pickedPoints();
            if (dragging.isEmpty() && draggingGroup == null) return null;
            return new java.awt.datatransfer.Transferable() {
                @Override public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors() { return new java.awt.datatransfer.DataFlavor[]{flavor}; }
                @Override public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor f) { return flavor.equals(f); }
                @Override public Object getTransferData(java.awt.datatransfer.DataFlavor f) { return dragging; }
            };
        }

        @Override
        public boolean canImport(TransferSupport support) {
            return support.isDrop() && support.isDataFlavorSupported(flavor);
        }

        @Override
        public boolean importData(TransferSupport support) {
            if (!canImport(support)) return false;
            TreePath p = ((JTree.DropLocation) support.getDropLocation()).getPath();
            Object o = p == null ? null : ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
            FlowRow toFlow = p == null ? null : flowRowOf((DefaultMutableTreeNode) p.getLastPathComponent());
            if (o instanceof FlowRow f) {
                if (dragging.isEmpty()) return false;
                store.setFlow(dragging, f.flow());
                return true;
            }
            if (toFlow != null && !dragging.isEmpty()) store.setFlow(dragging, toFlow.flow());
            String group = o instanceof GroupRow g ? g.path() : o instanceof Point pt ? pt.group : o instanceof FileRow fr ? fr.group() : "";
            Point before = o instanceof Point pt ? pt : null;
            if (draggingGroup != null) {
                if (FlowDebugStore.within(group, draggingGroup.path())) return false;
                store.moveGroupInto(draggingGroup.path(), group);
                return true;
            }
            if (dragging.isEmpty()) return false;
            store.moveTo(dragging, group, before);
            return true;
        }

        @Override
        protected void exportDone(JComponent source, java.awt.datatransfer.Transferable data, int action) {
            dragging = List.of();
            draggingGroup = null;
        }
    }

    // ---------- rows ----------

    private final class Renderer extends CheckboxTree.CheckboxTreeCellRenderer {
        @Override
        public void customizeRenderer(JTree t, Object value, boolean selected, boolean expanded, boolean leaf, int row, boolean focus) {
            Object o = ((DefaultMutableTreeNode) value).getUserObject();
            var r = getTextRenderer();
            if (o instanceof FlowRow f) {
                boolean active = f.flow().equals(flows.getActiveFlowName());
                r.setIcon(FlowTheme.ICON_FLOWS);
                r.append(f.flow().isEmpty() ? "Every flow" : f.flow(), active
                        ? new SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, new com.intellij.ui.JBColor(0x2E8B3A, 0x6FC27B))
                        : SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
                int n = 0;
                java.util.Enumeration<?> all = ((DefaultMutableTreeNode) value).depthFirstEnumeration();
                while (all.hasMoreElements()) if (((DefaultMutableTreeNode) all.nextElement()).getUserObject() instanceof Point) n++;
                r.append("   " + (n == 0 ? "no points" : n + (n == 1 ? " point" : " points")), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES);
                if (f.flow().isEmpty()) r.append("   points of no flow: shown in every flow", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES);
                else if (active) r.append("   ● active flow", new SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, new com.intellij.ui.JBColor(0x2E8B3A, 0x6FC27B)));
                return;
            }
            if (o instanceof FileRow f) {
                r.setIcon(com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByFileName(f.fileName()).getIcon());
                r.append(f.fileName(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
                int n = ((DefaultMutableTreeNode) value).getChildCount();
                r.append("   " + n + (n == 1 ? " point" : " points"), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES);
                return;
            }
            if (o instanceof GroupRow g) {
                r.setIcon(AllIcons.Nodes.Folder);
                // the active group of the active flow only (another flow's group becomes active when its flow is)
                String in = flowAt((DefaultMutableTreeNode) value);
                boolean active = in.equals(flows.getActiveFlowName()) && g.path().equals(store.getActiveGroup(in));
                java.awt.Color green = new com.intellij.ui.JBColor(0x2E8B3A, 0x6FC27B);
                r.append(FlowDebugStore.leafOf(g.path()), active ? new SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, green)
                        : SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
                int n = 0;
                java.util.Enumeration<?> all = ((DefaultMutableTreeNode) value).depthFirstEnumeration();
                while (all.hasMoreElements()) if (((DefaultMutableTreeNode) all.nextElement()).getUserObject() instanceof Point) n++;
                r.append("   " + (n == 0 ? "empty · drag points here" : n + (n == 1 ? " point" : " points")), SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES);
                if (active) r.append("   ● active group: new points go here", new SimpleTextAttributes(SimpleTextAttributes.STYLE_SMALLER, green));
                return;
            }
            if (!(o instanceof Point p)) return;
            boolean gone = !p.parked && FlowPointSync.breakpointOf(project, p) == null;
            r.setIcon(p.parked ? AllIcons.Debugger.Db_disabled_breakpoint : gone ? AllIcons.Debugger.Db_invalid_breakpoint : p.enabled ? AllIcons.Debugger.Db_set_breakpoint : AllIcons.Debugger.Db_disabled_breakpoint);
            boolean named = p.name != null && !p.name.isBlank();
            r.append(p.title(), p.enabled ? SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES : SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES);
            if (named) r.append("  " + p.where(), SimpleTextAttributes.REGULAR_ATTRIBUTES);
            if (!p.method().isEmpty()) r.append("  " + p.method(), SimpleTextAttributes.GRAYED_ATTRIBUTES);

            if (!p.targetFlow.isEmpty() || !p.targetGroup.isEmpty()) {
                FlowDebugStore debug = FlowDebugStore.get(project);
                String where = (p.targetFlow.isEmpty() ? "active flow" : debug.title(p.targetFlow))
                        + (p.targetGroup.isEmpty() ? "" : " › " + p.targetGroup.replace(FlowDebugStore.SEP, " › "));
                r.append("   → " + where, new SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, new com.intellij.ui.JBColor(0x2E8B3A, 0x6FC27B)));
            }
            if (gone) r.append("   breakpoint removed · turn on to make it again", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES);
            if (p.parked) r.append("   hidden from the editor until its flow is active", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES);
        }
    }

    private void allFlowsTurned(boolean on) {
        FlowDebugStore.get(project).setAllFlows(on);
        reloadLater(); // the button is already on / off: the listener sees no change, so the list is shown again here
    }

    @Override
    public void dispose() {
        store.removeListener(onChange);
        flows.removeListener(flowsChanged);
        flows.removeRenameListener(renamed);
        debug.removeListener(debugChanged);
    }
}
