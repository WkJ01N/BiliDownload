"""Cross-client fixtures, with network boundaries mocked at the Python bridge."""
import copy
import json
import re
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch
from urllib.parse import parse_qs, urlsplit

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "youtube"))
import bridge
import xpost


def unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate fixture key")
    return obj


def load(name):
    path = ROOT / "tests" / "golden" / (name + ".json")
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)


SCHEMA = json.loads((ROOT / "docs" / "portable-backup.schema.json").read_text(encoding="utf-8"))
SUPPORTED_KEYWORDS = {
    "$schema", "$defs", "$ref", "$comment", "title", "description", "type", "enum", "const", "not",
    "if", "then", "else", "required", "properties", "additionalProperties", "items", "maxItems",
    "minimum", "maximum", "minLength", "maxLength", "pattern",
}


def matches(value, rule):
    """Check the subset used by the repository schema without installing a test dependency."""
    if isinstance(rule, bool):
        return rule
    if unknown := rule.keys() - SUPPORTED_KEYWORDS:
        raise AssertionError(f"Unsupported schema keywords {unknown}")
    if "$ref" in rule:
        return matches(value, SCHEMA["$defs"][rule["$ref"].split("/")[-1]])
    if "type" in rule:
        types = {"object": dict, "array": list, "integer": int, "boolean": bool, "string": str}
        if type(value) is not types[rule["type"]]:
            return False
    if ("enum" in rule and value not in rule["enum"]) or ("const" in rule and value != rule["const"]):
        return False
    if "not" in rule and matches(value, rule["not"]):
        return False
    if "if" in rule:
        branch = "then" if matches(value, rule["if"]) else "else"
        if not matches(value, rule.get(branch, True)):
            return False
    if isinstance(value, dict):
        properties = rule.get("properties", {})
        return set(rule.get("required", ())) <= value.keys() and all(
            matches(item, properties.get(key, rule.get("additionalProperties", True))) for key, item in value.items()
        )
    if isinstance(value, list):
        return len(value) <= rule.get("maxItems", len(value)) and all(matches(x, rule.get("items", True)) for x in value)
    if isinstance(value, str):
        return (rule.get("minLength", 0) <= len(value) <= rule.get("maxLength", len(value))
                and re.search(rule.get("pattern", ""), value) is not None)
    if type(value) is int:
        return rule.get("minimum", value) <= value <= rule.get("maximum", value)
    return True


class GoldenContractTests(unittest.TestCase):
    def test_fixture_inventory_and_platform_coverage(self):
        paths = ROOT / "tests" / "golden"
        self.assertEqual({p.stem for p in paths.glob("*.json")}, {"links", "naming", "queue", "backup", "audio"})
        links = load("links")
        sites = {"bilibili", "youtube", "netease", "x", *bridge.PLATFORMS}
        self.assertEqual({row["site"] for row in links}, sites | {"mixed"})
        for site in sites:
            kinds = {x["kind"] for x in links if x["site"] == site}
            required = {"long", "short", "reject"} if site in {"bilibili", "youtube", "netease", "x", *bridge.SHORT_HOSTS} else {"long", "reject"}
            self.assertTrue(required <= kinds, site)
        self.assertTrue(any(row["site"] == "mixed" and len(row["expected"]) >= 7 for row in links))
        for group in (links, load("naming")["normalize"], load("naming")["render"], load("queue")["actions"],
                      load("backup")["invalid"], load("audio")["signatures"], load("audio")["routing"]):
            self.assertTrue(group)
            self.assertEqual(len(group), len({row["id"] for row in group}))
        for row in links:
            self.assertEqual(row["kind"] == "reject", not row["expected"], row["id"])
            self.assertEqual(row["expected"], list(dict.fromkeys(row["expected"])), row["id"])

    def test_platform_public_and_request_addresses(self):
        for row in load("links"):
            site = row["site"]
            if site not in bridge.PLATFORMS:
                continue
            with self.subTest(row["id"]):
                result = bridge.platform_url(site, row["input"])
                if not row["expected"]:
                    self.assertIsNone(result)
                    continue
                request, = row["expected"]
                public = row.get("public", request)
                self.assertEqual(result[0], public)
                self.assertEqual(result[2], row["kind"] == "short")
                # Redirects may preserve a discovery path. A client request must be idempotent.
                self.assertEqual(bridge.platform_url(site, request), (public, request, result[2]))
                if "xsec_token" in row["input"]:
                    self.assertEqual(result[1], request)
                self.assertNotIn("xsec_token", public)

    def test_platform_ids_have_a_separate_limit_from_share_codes(self):
        public = next(row["expected"][0] for row in load("links") if row["id"] == "soundcloud-long")
        media_id = "T" * 128
        self.assertEqual(bridge.platform_entry({"id": media_id}, "soundcloud", public)["id"], media_id)
        with self.assertRaisesRegex(bridge.EngineError, "^PlatformUnavailable$"):
            bridge.platform_entry({"id": media_id + "T"}, "soundcloud", public)

    def test_youtube_request_targets(self):
        for row in load("links"):
            if row["site"] != "youtube":
                continue
            with self.subTest(row["id"]), patch.object(bridge, "ydl_module", create=True) as module:
                url = urlsplit(row["input"])
                query = parse_qs(url.query)
                listing = url.path == "/playlist"
                identifier = url.path[1:] if url.hostname == "youtu.be" else query["list" if listing else "v"][0]
                request = {"op": "playlist" if listing else "subtitles", "id": identifier,
                           "music": url.hostname == "music.youtube.com"}
                if not row["expected"]:
                    with self.assertRaisesRegex(bridge.EngineError, "^InvalidLink$"):
                        bridge.execute_request(request, "", ROOT, None, None)
                    module.YoutubeDL.assert_not_called()
                    continue
                client = module.YoutubeDL.return_value.__enter__.return_value
                client.extract_info.return_value = {"id": identifier, "entries": [], "title": "fixture"}
                with patch.object(bridge, "fetch_subtitles", return_value=[]):
                    bridge.execute_request(request, "", ROOT, None, None)
                client.extract_info.assert_called_once_with(row["expected"][0], download=False)

    def test_x_post_identity_excludes_selector(self):
        for row in load("links"):
            if row["site"] != "x" or row["kind"] != "long":
                continue
            post = urlsplit(row["input"]).path.split("/status/")[1].split("/")[0]
            tweet = {"__typename": "Tweet", "rest_id": post, "legacy": {"full_text": "fixture"}}
            with self.subTest(row["id"]), patch.object(xpost, "read_tweet", return_value=tweet):
                data = xpost.execute_x({"op": "inspect", "id": post}, ROOT, MagicMock(), None, None)
                self.assertEqual(data["url"], row["expected"][0].split("/photo/")[0].split("/video/")[0])

    def test_portable_documents_against_published_schema(self):
        fixture = load("backup")
        documents = {doc["schemaVersion"]: doc for doc in fixture["documents"]}
        self.assertEqual(set(documents), set(SCHEMA["properties"]["schemaVersion"]["enum"]))
        raw = dict(documents[2], links=fixture["importLinks"])
        self.assertTrue(matches(raw, SCHEMA))
        self.assertIn("xsec_token", json.dumps(raw))
        self.assertNotIn("fixture-private", json.dumps(documents))
        for version, document in documents.items():
            self.assertTrue(matches(document, SCHEMA), version)
            for links in document["links"].values():
                self.assertEqual(links, list(dict.fromkeys(links)))
                for url in links:
                    self.assertNotIn("xsec_token", url)
                    self.assertNotIn("fixture-private", url)
        for row in fixture["invalid"]:
            with self.subTest(row["id"]):
                document = copy.deepcopy(documents[row["base"]])
                parent = document
                *path, key = row["path"].split(".")
                for part in path:
                    parent = parent[part]
                if "value" in row:
                    parent[key] = row["value"]
                else:
                    del parent[key]
                # Host eligibility and template variable names are additional native checks.
                self.assertEqual(matches(document, SCHEMA), row.get("nativeOnly", False))

    def test_expected_file_names_are_portable(self):
        naming = load("naming")
        variables = set(naming["variables"])
        self.assertEqual(variables, {v for row in naming["render"] for v in re.findall(r"\{(\w+)\}", row["template"])})
        for row in naming["normalize"] + naming["render"]:
            with self.subTest(row["id"]):
                name = row["expected"]
                self.assertNotRegex(name, r'[\x00-\x1f\x7f-\x9f<>:"/\\|?*]')
                self.assertTrue(name.endswith(row["extension"]))
                stem = name.removesuffix(row["extension"])
                self.assertTrue(0 < len(stem) <= 100)
                self.assertEqual(stem, stem.rstrip(". "))
                self.assertNotRegex(stem.split(".")[0].rstrip().upper(), r"^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|(?:COM|LPT)[1-9¹²³])$")

    def test_queue_matrix_and_backup_states(self):
        queue = load("queue")
        states = set(queue["restart"])
        self.assertEqual(states, {row["state"] for row in load("backup")["exportTasks"]})
        for target in queue["restart"].values():
            self.assertEqual(queue["restart"][target], target)
        self.assertEqual(set(queue["stops"]), {"Paused", "Canceled"})
        for target, sources in queue["stops"].items():
            self.assertTrue(set(sources) <= states - {"Completed", "Canceled", target})
        pause = next(row for row in queue["actions"] if row["id"] == "PauseAll")
        self.assertEqual(pause["from"], queue["stops"]["Paused"])
        for action in queue["actions"]:
            self.assertTrue(set(action["from"]) <= states)
            if action["to"] is None:
                self.assertEqual(action["from"], [action["id"].removeprefix("Clear")])
            else:
                self.assertIn(action["to"], states)
                self.assertFalse(set(action["from"]) & {"Canceled", "Completed", action["to"]})

    def test_header_corpus_is_unambiguous(self):
        audio = load("audio")
        signatures = {x["id"]: bytes.fromhex(x["head"]) for x in audio["signatures"]}
        self.assertEqual({key: len(value) for key, value in signatures.items()},
                         {"ncm": 8, "kwm": 16, "kwm-zero": 16, "xm": 12, "kgm": 16, "vpr": 16})
        for key, head in signatures.items():
            self.assertFalse(any(head.startswith(other) for name, other in signatures.items() if key != name))
        for row in audio["routing"]:
            head = bytes.fromhex(row["head"])
            if not row["expected"]:
                self.assertFalse(head.startswith(tuple(signatures.values())), row["id"])
