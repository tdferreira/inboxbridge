import runpy
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

inventory = runpy.run_path(str(Path(__file__).with_name("resolved-pom.py")))["inventory"]


class InventoryTests(unittest.TestCase):
    def test_scopes_and_classifiers_survive_module_annotations(self):
        project = ET.fromstring(inventory(["", "The following files have been resolved:",
                                           "  demo:api:jar:1.1:compile -- module demo",
                                           "  demo:api:jar:tests:1.1:test (optional)"]))
        api, tests = project.findall("dependencies/dependency")
        self.assertEqual(api.findtext("version"), "1.1")
        self.assertEqual(api.findtext("scope"), "compile")
        self.assertIsNone(api.find("classifier"))
        self.assertEqual(tests.findtext("classifier"), "tests")
        self.assertEqual(tests.findtext("scope"), "test")

    def test_empty_or_invalid_report_is_rejected(self):
        for lines in ([], ["unexpected"]):
            with self.assertRaises(ValueError):
                inventory(lines)


if __name__ == "__main__":
    unittest.main()
