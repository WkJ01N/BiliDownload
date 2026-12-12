import json
import unittest
from pathlib import Path


SCHEMA = json.loads(
    (Path(__file__).resolve().parents[2] / "docs" / "portable-backup.schema.json").read_text(encoding="utf-8")
)


class PortableBackupSchemaTests(unittest.TestCase):
    def test_versions_share_the_same_strict_portable_settings(self):
        self.assertEqual(SCHEMA["properties"]["schemaVersion"]["enum"], [1, 2])
        settings = SCHEMA["properties"]["settings"]
        common = {"theme", "accentColor", "listDensity", "fileNameTemplate", "network", "downloads"}
        for obj, required, allowed in (
            (SCHEMA, {"schemaVersion", "settings", "links"}, {"schemaVersion", "settings", "links"}),
            (settings, common, common | {"ui"}),
        ):
            self.assertIs(obj["additionalProperties"], False)
            self.assertEqual(set(obj["required"]), required)
            self.assertEqual(set(obj["properties"]), allowed)

    def test_ui_is_required_in_v2_and_forbidden_in_v1(self):
        self.assertEqual(SCHEMA["if"]["properties"]["schemaVersion"], {"const": 2})
        self.assertIn("ui", SCHEMA["then"]["properties"]["settings"]["required"])
        self.assertIs(SCHEMA["else"]["properties"]["settings"]["properties"]["ui"], False)

    def test_ui_is_limited_to_four_required_booleans(self):
        ui = SCHEMA["properties"]["settings"]["properties"]["ui"]
        self.assertEqual(ui["$ref"], "#/$defs/ui")
        definition = SCHEMA["$defs"]["ui"]
        fields = {
            "autoJumpToQueueOnDownload", "autoJumpToCompletedOnFinish",
            "showSettingDescriptions", "showHomeQuickFab",
        }
        self.assertEqual(definition["type"], "object")
        self.assertIs(definition["additionalProperties"], False)
        self.assertEqual(set(definition["required"]), fields)
        self.assertEqual(definition["properties"], {name: {"type": "boolean"} for name in fields})
