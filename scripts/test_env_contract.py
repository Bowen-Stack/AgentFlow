#!/usr/bin/env python3
"""Regression tests for the deployment environment contract checker."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

from check_env_contract import (
    collect_python_env,
    parse_env_keys,
    validate_env_semantics,
    validate_supported_node_types,
)


class EnvContractTest(unittest.TestCase):
    def test_python_settings_aliases_and_explicit_reads_are_collected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "engine-api" / "app"
            app.mkdir(parents=True)
            (app / "config.py").write_text(
                """class Settings:
    pg_dsn: str = ''
    engine_token: str = Field(validation_alias=AliasChoices(
        'AF_ENGINE_INTERNAL_TOKEN', 'AF_INTERNAL_TOKEN'))

os.getenv('AF_LLM_STREAM_INCLUDE_USAGE', '')
os.environ.get('AF_ENV', '')
os.environ['AF_PRODUCTION']
os.getenv('SPRING_PROFILES_ACTIVE', '')
""",
                encoding="utf-8",
            )

            found = collect_python_env(root)

        self.assertEqual(
            set(found),
            {
                "AF_PG_DSN",
                "AF_ENGINE_INTERNAL_TOKEN",
                "AF_INTERNAL_TOKEN",
                "AF_LLM_STREAM_INCLUDE_USAGE",
                "AF_ENV",
                "AF_PRODUCTION",
            },
        )
        self.assertNotIn("AF_ENGINE_TOKEN", found)

    def test_empty_mysql_username_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "local.env.example"
            path.write_text("AF_MYSQL_USER=\n", encoding="utf-8")
            errors = validate_env_semantics(path)
        self.assertEqual(len(errors), 1)
        self.assertIn("AF_MYSQL_USER", errors[0])

    def test_supported_node_types_example_must_match_engine_defaults(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "engine-api" / "app"
            app.mkdir(parents=True)
            (app / "config.py").write_text(
                """class Settings:
    supported_node_types: frozenset[str] = frozenset(
        {
            "start",
            "agent",
        }
    )
""",
                encoding="utf-8",
            )
            env = root / "local.env.example"
            env.write_text(
                'AF_SUPPORTED_NODE_TYPES=["start","agent"]\n', encoding="utf-8"
            )
            self.assertEqual(validate_supported_node_types(env, root), [])

            env.write_text('AF_SUPPORTED_NODE_TYPES=["start"]\n', encoding="utf-8")
            errors = validate_supported_node_types(env, root)
        self.assertEqual(len(errors), 1)
        self.assertIn("agent", errors[0])

    def test_supported_node_types_rejects_unknown_types_and_bad_json(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "engine-api" / "app"
            app.mkdir(parents=True)
            (app / "config.py").write_text(
                'class Settings:\n    supported_node_types: frozenset[str] = frozenset({"start"})\n',
                encoding="utf-8",
            )
            env = root / "local.env.example"
            env.write_text(
                'AF_SUPPORTED_NODE_TYPES=["start","ghost"]\n', encoding="utf-8"
            )
            errors = validate_supported_node_types(env, root)
            self.assertEqual(len(errors), 1)
            self.assertIn("ghost", errors[0])

            env.write_text("AF_SUPPORTED_NODE_TYPES=not-json\n", encoding="utf-8")
            bad_json = validate_supported_node_types(env, root)
        self.assertEqual(len(bad_json), 1)
        self.assertIn("JSON", bad_json[0])

    def test_explicit_mysql_username_and_commented_example_are_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "local.env.example"
            path.write_text(
                "AF_MYSQL_USER=root\n# AF_OPTIONAL_EXAMPLE=value\n", encoding="utf-8"
            )
            self.assertEqual(validate_env_semantics(path), [])
            self.assertEqual(
                set(parse_env_keys(path)), {"AF_MYSQL_USER", "AF_OPTIONAL_EXAMPLE"}
            )


if __name__ == "__main__":
    unittest.main()
