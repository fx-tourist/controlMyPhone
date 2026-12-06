"""UI normalization and diff correctness, without contacting a real phone."""
import copy
import unittest

import server


def label(text="目标", **fields):
    return {"className": "android.widget.TextView", "id": "app:id/label",
            "text": text, "bounds": "[10,10][110,60]", **fields}


def snapshot(*nodes):
    # Nested same-position labels can be distinct accessibility nodes. Keeping
    # them on one branch avoids the independent sibling-occlusion heuristic.
    root = {"className": "FrameLayout", "bounds": "[0,0][200,200]", "children": []}
    parent = root
    for node in nodes:
        child = copy.deepcopy(node)
        parent["children"] = [child]
        parent = child
    return server._snapshot_of({"packageName": "test.app", "screen": [200,200],
                               "root": root})


def diff(old, new):
    return server._diff_snaps(old, new, {"added", "removed", "changed"})


class TreeNormalizationTests(unittest.TestCase):
    def test_pruning_empty_children_also_collapses_new_single_child_chains(self):
        leaf = label()
        tree = {"className": "FrameLayout", "children": [
            {"className": "LinearLayout", "children": [leaf, {"className": "View"}]},
            {"className": "ImageView"},
        ]}
        result = server.slim_tree(tree)
        self.assertEqual(result["text"], "目标")
        self.assertNotIn("children", result)
        self.assertEqual(result, server.slim_tree(result))

    def test_clickable_parent_and_child_geometry_stay_separate(self):
        result = server.slim_tree({"className": "LinearLayout", "clickable": True,
            "bounds": "[0,0][200,200]", "children": [label()]})
        self.assertTrue(result["clickable"])
        self.assertEqual(result["bounds"], "[0,0][200,200]")
        self.assertEqual(result["children"][0]["bounds"], "[10,10][110,60]")

    def test_scrollable_parent_is_not_folded(self):
        result = server.slim_tree({"className": "ScrollView", "scrollable": True,
            "bounds": "[0,0][200,200]", "children": [label()]})
        self.assertTrue(result["scrollable"])
        self.assertEqual(len(result["children"]), 1)

    def test_stateful_parent_is_not_folded(self):
        for field, value in [("enabled", False), ("visible", False), ("focused", True)]:
            with self.subTest(field=field):
                result = server.slim_tree({"className": "FrameLayout", field: value,
                    "bounds": "[0,0][200,200]", "children": [label()]})
                self.assertIs(result[field], value)
                self.assertEqual(result["children"][0]["text"], "目标")

    def test_stateful_leaf_is_not_discarded_as_empty(self):
        for field in ("enabled", "visible"):
            with self.subTest(field=field):
                result = server.slim_tree({"className": "View", field: False, "bounds": "[0,0][20,20]"})
                self.assertIs(result[field], False)

    def test_aliases_are_canonicalized_without_mutating_input(self):
        tree = {"className": "FrameLayout", "bounds": "[0,0][200,200]", "children": [
            {"className": "View", "contentDescription": "开关", "stateDescription": "关闭",
             "bounds": "[10,10][110,60]"}]}
        original = copy.deepcopy(tree)
        result = server.slim_tree(tree)
        self.assertEqual(tree, original)
        self.assertEqual(result["desc"], "开关")
        self.assertEqual(result["stateDesc"], "关闭")
        self.assertNotIn("contentDescription", result)
        self.assertNotIn("stateDescription", result)

    def test_scroll_clip_offscreen_flag_survives_full_tree_and_snapshot(self):
        tree = {"className": "FrameLayout", "bounds": "[0,0][200,200]", "children": [
            {"className": "ScrollView", "scrollable": True, "bounds": "[0,0][200,80]",
             "children": [label(bounds="[10,100][110,150]")]}, label("其他", bounds="[0,180][100,200]")]}
        result = server.slim_tree(tree)
        target = next(n for n in server._iter_nodes(result) if n.get("text") == "目标")
        self.assertTrue(target["offscreen"])
        snap = server._snapshot_of({"root": tree})
        self.assertTrue(next(n for n in snap["index"].values() if n.get("text") == "目标")["offscreen"])
        self.assertEqual(result, server.slim_tree(result))


class TreeDiffTests(unittest.TestCase):
    def test_disabled_and_visibility_transitions_are_changes_in_both_directions(self):
        for field in ("enabled", "visible"):
            with self.subTest(field=field):
                normal, inactive = snapshot(label()), snapshot(label(**{field: False}))
                self.assertNotEqual(server._snap_sig(normal), server._snap_sig(inactive))
                for old, new in ((normal, inactive), (inactive, normal)):
                    result = diff(old, new)
                    self.assertEqual(result["changedCount"], 1)
                    self.assertEqual(result["addedCount"], 0)
                    self.assertEqual(result["removedCount"], 0)

    def test_other_interaction_state_transitions_are_not_silently_ignored(self):
        for field in ("focused", "checked", "selected", "editable", "clickable", "scrollable", "offscreen"):
            with self.subTest(field=field):
                result = diff(snapshot(label()), snapshot(label(**{field: True})))
                self.assertEqual(result["changedCount"], 1)

    def test_absent_defaults_equal_explicit_defaults(self):
        self.assertTrue(diff(snapshot(label()), snapshot(label(enabled=True, visible=True, focused=False)))["noChange"])

    def test_duplicate_nodes_are_all_preserved_and_reorder_is_no_change(self):
        first, second = label("甲"), label("乙")
        old, new = snapshot(first, second), snapshot(second, first)
        self.assertEqual(len(old["index"]), 2)
        self.assertEqual(server._snap_sig(old), server._snap_sig(new))
        self.assertTrue(diff(old, new)["noChange"])

    def test_removing_one_duplicate_does_not_change_the_survivor(self):
        result = diff(snapshot(label("甲"), label("乙")), snapshot(label("乙")))
        self.assertEqual(result["removedCount"], 1)
        self.assertEqual(result["removed"][0]["text"], "甲")
        self.assertEqual(result["changedCount"], 0)
        self.assertEqual(result["addedCount"], 0)

    def test_identical_duplicates_preserve_multiplicity(self):
        old, new = snapshot(label(), label()), snapshot(label())
        self.assertEqual(len(old["index"]), 2)
        self.assertEqual(diff(old, new)["removedCount"], 1)
        self.assertEqual(diff(new, old)["addedCount"], 1)

    def test_one_remaining_duplicate_state_change_is_reported_once(self):
        result = diff(snapshot(label("甲"), label("乙")), snapshot(label("丙"), label("乙")))
        self.assertEqual(result["changedCount"], 1)
        self.assertEqual(result["changed"][0]["before"]["text"], "甲")
        self.assertEqual(result["changed"][0]["after"]["text"], "丙")
        self.assertEqual(result["addedCount"] + result["removedCount"], 0)

    def test_multiple_ambiguous_changes_do_not_guess_duplicate_identities(self):
        result = diff(snapshot(label("甲"), label("乙")), snapshot(label("丙"), label("丁")))
        self.assertEqual(result["changedCount"], 0)
        self.assertEqual(result["addedCount"], 2)
        self.assertEqual(result["removedCount"], 2)

    def test_unique_movement_is_changed_but_repeated_identity_movement_is_not_guessed(self):
        moved = label(bounds="[10,70][110,120]")
        result = diff(snapshot(label()), snapshot(moved))
        self.assertEqual(result["changedCount"], 1)
        self.assertTrue(result["changed"][0]["moved"])
        result = diff(snapshot(label(), label("乙")), snapshot(moved, label("乙")))
        self.assertEqual(result["changedCount"], 0)
        self.assertEqual(result["addedCount"], 1)
        self.assertEqual(result["removedCount"], 1)

    def test_identity_fields_containing_separator_do_not_collide(self):
        first = label("甲", desc="a|b", id="c")
        second = label("乙", desc="a", id="b|c")
        self.assertNotEqual(server._base_of(first), server._base_of(second))


if __name__ == "__main__":
    unittest.main()
