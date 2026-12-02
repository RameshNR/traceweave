package com.example.flowtracker.model;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Groups inside groups (Debug Data, the Flow tab, Debugger Points), the active group, and pasted data read as fields. */
class FlowGroupsTest {

    private static FlowSnapshot value(String flow, String group, String name) {
        FlowSnapshot s = new FlowSnapshot();
        s.name = name;
        s.flowName = flow;
        s.group = group;
        s.fileUrl = "file:///B.java";
        s.fileName = "B.java";
        s.line = 26;
        s.value = new FlowValue(name);
        return s;
    }

    @Test
    void subGroupsMoveRenameAndUngroupWithTheirValues() {
        FlowDebugStore store = new FlowDebugStore();
        store.addGroup("Flow 1", "A/B");
        FlowSnapshot inB = value("Flow 1", "A/B", "booking");
        store.add(inB);
        assertEquals(List.of("A", "A/B"), store.groups("Flow 1"), "a sub-group's group is there too, first");

        store.renameGroup("Flow 1", "A", "Trips");
        assertEquals("Trips/B", inB.group, "its sub-groups' values follow");

        store.moveGroupInto("Flow 1", "Trips/B", "");
        assertEquals("B", inB.group, "out to the top");
        store.moveGroupInto("Flow 1", "Trips", "Trips"); // not into itself
        assertTrue(store.groups("Flow 1").contains("Trips"));

        store.addGroup("Flow 1", "Trips/C");
        FlowSnapshot inC = value("Flow 1", "Trips/C", "trip");
        store.add(inC);
        store.deleteGroup("Flow 1", "Trips"); // Ungroup: what was in it goes up a level
        assertEquals("C", inC.group);
        assertFalse(store.groups("Flow 1").contains("Trips"));
    }

    @Test
    void newValuesGoToTheActiveGroup() {
        FlowDebugStore store = new FlowDebugStore();
        store.addGroup("Flow 1", "Checkout");
        store.setTarget("Flow 1", "Checkout");
        FlowSnapshot s = value("Flow 1", "", "cart");
        store.add(s);
        assertEquals("Checkout", s.group);
        store.deleteGroup("Flow 1", "Checkout");
        assertEquals("", store.getTarget("Flow 1"), "a group that is gone isn't active");
    }

    @Test
    void flowGroupsAndTheActiveGroup() {
        FlowStore flows = new FlowStore();
        flows.addGroup("Search");
        flows.setTarget("Search");
        FlowEntry e = new FlowEntry("A.java", "file:///A.java", "A", "run()", 3, "go();");
        flows.add(e);
        assertEquals("Search", e.group, "a new line goes to the active group");
        flows.renameGroup("Search", "Search/Trips"); // not into itself
        assertEquals("Search", e.group);
        flows.moveGroupInto("Search", "Trips");
        assertEquals("Trips/Search", e.group);
        assertEquals(List.of("Trips", "Trips/Search"), flows.groups());
        flows.deleteGroup("Trips/Search");
        assertEquals("Trips", e.group, "Ungroup: up into the group it was in");
    }

    @Test
    void aDebuggerPointSendsItsValuesWhereItSays() {
        FlowPointStore points = new FlowPointStore();
        FlowPointStore.Point p = new FlowPointStore.Point();
        p.fileUrl = "file:///B.java";
        p.line = 26;
        points.add(p);
        FlowSnapshot s = value("Flow 1", "", "booking");
        assertFalse(points.route(s), "no target: as usual");
        points.setTarget(List.of(p), "Flow 2", "Checkout");
        assertTrue(points.route(s));
        assertEquals("Flow 2", s.flowName);
        assertEquals("Checkout", s.group);

        points.addGroup("G/Sub");
        points.moveTo(List.of(p), "G/Sub", null);
        points.renameGroup("G", "Points");
        assertEquals("Points/Sub", p.group);
        String json = FlowPointStore.toJson(points.points(), points.groups());
        List<String> groups = new java.util.ArrayList<>();
        List<FlowPointStore.Point> back = FlowPointStore.fromJson(json, groups);
        assertNotNull(back);
        assertEquals(26, back.get(0).line);
        assertEquals("Points/Sub", back.get(0).group);
        assertTrue(groups.contains("Points/Sub"));
        assertNull(FlowPointStore.fromJson("{\"a\": 1}", groups), "not an export of Debugger Points");
    }

    @Test
    void pastedTextAndToStringAreReadAsFields() {
        FlowValue text = FlowDataParse.parse("booking", """
                booking =   {BookingDto}
                    reference = "BK-1043"  {String}
                    seats = 2
                    trip =   {TripDto}
                        id = "TR-102"  {String}
                """);
        assertNotNull(text);
        assertEquals("booking", text.name);
        assertEquals(3, text.children.size());
        assertEquals("\"BK-1043\"", text.children.get(0).value);
        assertEquals("TR-102", text.children.get(2).children.get(0).value.replace("\"", ""));

        FlowValue lombok = FlowDataParse.parse("booking", "BookingDto(reference=BK-1043, seats=2, trip=TripDto(id=TR-102), tags=[a, b])");
        assertNotNull(lombok);
        assertEquals("BookingDto", lombok.type);
        assertEquals("\"BK-1043\"", lombok.children.get(0).value, "a word is text");
        assertEquals("2", lombok.children.get(1).value, "a number stays a number");
        assertEquals("TripDto", lombok.children.get(2).type);
        assertEquals(2, lombok.children.get(3).children.size());

        FlowValue plain = FlowDataParse.parse("v", "BookingDto{reference='BK-1043', status=CONFIRMED}");
        assertNotNull(plain);
        assertEquals("\"BK-1043\"", plain.children.get(0).value);

        assertNull(FlowDataParse.parse("v", "just a log line (nothing to read)"));
        assertEquals("", FlowDataParse.kind("hello"));
        assertEquals("JSON", FlowDataParse.kind("{\"a\": 1}"));
    }
}
