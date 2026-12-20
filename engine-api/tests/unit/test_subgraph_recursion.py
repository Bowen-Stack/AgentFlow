"""子工作流递归保护与运行时子图深度限制（与文档声明的 4 层一致）。"""

from __future__ import annotations

from typing import Any

from app.engine.requests import ExecuteRequest
from app.events.types import EventType

from .conftest import make_execute_request, make_stack
from .test_scheduler import wait_terminal


class MapResolver:
    def __init__(self, dsLs: dict[str, dict[str, Any]]) -> None:
        self._dsls = dsLs
        self.calls: list[str] = []

    async def resolve(self, *, definition_id, space_id, version_id) -> dict[str, Any]:
        self.calls.append(definition_id)
        return self._dsls[definition_id]


def _calls_dsl(definition_id: str) -> dict[str, Any]:
    return {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "sub",
                "type": "subworkflow",
                "config": {"definitionId": definition_id, "versionPolicy": "LATEST_PUBLISHED"},
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "sub"}, {"from": "sub", "to": "end"}],
    }


async def test_self_calling_subworkflow_is_rejected(settings, fake_redis, mem_store):
    dsl = _calls_dsl("self-def")
    resolver = MapResolver({"self-def": dsl})
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store, subworkflow_resolver=resolver)
    req = ExecuteRequest.model_validate(make_execute_request(dsl, initialVariables={}))
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "FAILED"

    assert len(resolver.calls) == 2  # 顶层解析一次 + 子图内解析一次后即被拒绝
    events = await mem_store.read_all(req.execution_id)
    failed = next(e for e in events if e.event_type == EventType.NODE_FAILED and e.node_key)
    assert failed.payload["errorCode"] == "SUBWF-RECURSION-001"
    terminal = next(e for e in events if e.event_type == EventType.EXECUTION_FAILED)
    assert terminal.payload["errorCode"] == "SUBWF-RECURSION-001"


async def test_mutual_subworkflow_recursion_is_rejected(settings, fake_redis, mem_store):
    parent = _calls_dsl("def-a")
    resolver = MapResolver(
        {
            "def-a": _calls_dsl("def-b"),
            "def-b": _calls_dsl("def-a"),
        }
    )
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store, subworkflow_resolver=resolver)
    req = ExecuteRequest.model_validate(make_execute_request(parent, initialVariables={}))
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "FAILED"

    assert resolver.calls == ["def-a", "def-b", "def-a"]
    events = await mem_store.read_all(req.execution_id)
    failed = next(e for e in events if e.event_type == EventType.NODE_FAILED and e.node_key)
    assert failed.payload["errorCode"] == "SUBWF-RECURSION-001"
    assert "def-a -> def-b -> def-a" in failed.payload["message"]


def _nested_loop_dsl(levels: int) -> dict[str, Any]:
    def leaf_graph(level: int) -> dict[str, Any]:
        return {
            "nodes": [
                {
                    "key": f"leaf_{level}",
                    "type": "transform",
                    "config": {"mappings": [{"target": "vars.leaf", "template": "x"}]},
                },
                {
                    "key": f"leaf_end_{level}",
                    "type": "end",
                    "config": {"resultMapping": {"v": "1"}},
                },
            ],
            "edges": [{"from": f"leaf_{level}", "to": f"leaf_end_{level}"}],
        }

    def loop_node(level: int) -> dict[str, Any]:
        if level >= levels:
            body = leaf_graph(level)
        else:
            inner_key = f"loop_{level + 1}"
            body = {
                "nodes": [
                    {
                        "key": inner_key,
                        "type": "loop",
                        "config": {
                            "itemsExpression": "vars.tags",
                            "itemVar": "item",
                            "indexVar": "index",
                            "maxIterations": 10,
                            "body": loop_node(level + 1)["config"]["body"],
                        },
                    },
                    {
                        "key": f"tail_{level}",
                        "type": "transform",
                        "config": {"mappings": [{"target": "vars.tail", "template": "y"}]},
                    },
                ],
                "edges": [{"from": inner_key, "to": f"tail_{level}"}],
            }
        return {
            "key": f"loop_{level}",
            "type": "loop",
            "config": {
                "itemsExpression": "vars.tags",
                "itemVar": "item",
                "indexVar": "index",
                "maxIterations": 10,
                "body": body,
            },
        }

    return {
        "dslVersion": "1.0",
        "variables": {"tags": {"type": "array", "required": True}},
        "defaults": {"timeoutMs": 5000, "maxParallelism": 2},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            loop_node(1),
            {"key": "end", "type": "end", "config": {"resultMapping": {"ok": "1"}}},
        ],
        "edges": [{"from": "start", "to": "loop_1"}, {"from": "loop_1", "to": "end"}],
    }


async def test_runtime_subgraph_depth_allows_four_levels(settings, fake_redis, mem_store):
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    req = ExecuteRequest.model_validate(
        make_execute_request(_nested_loop_dsl(4), initialVariables={"tags": [1]})
    )
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "SUCCEEDED"


async def test_runtime_subgraph_depth_rejects_fifth_level(settings, fake_redis, mem_store):
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store)
    req = ExecuteRequest.model_validate(
        make_execute_request(_nested_loop_dsl(5), initialVariables={"tags": [1]})
    )
    await dispatcher.submit(req)
    assert await wait_terminal(mem_store, req.execution_id) == "FAILED"
    events = await mem_store.read_all(req.execution_id)
    failed = next(e for e in events if e.event_type == EventType.NODE_FAILED and e.node_key)
    assert failed.payload["errorCode"] == "SUBGRAPH-DEPTH-001"
    assert "4 levels" in failed.payload["message"]
