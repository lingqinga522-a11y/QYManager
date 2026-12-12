"""Minecraft 服务器管理查询插件（配合 QYManager 服务端插件）。"""

from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

import aiohttp

from astrbot.api import AstrBotConfig, logger
from astrbot.api import message_components as Comp
from astrbot.api.event import AstrMessageEvent, filter
from astrbot.api.star import Context, Star

PLUGIN_NAME = "astrbot_plugin_mcmanager"


@dataclass
class Cfg:
    base_url: str = "http://127.0.0.1:8765"
    token: str = ""
    timeout: int = 15
    admin_ids: tuple[str, ...] = ()

    @classmethod
    def load(cls, raw: dict | None) -> "Cfg":
        raw = dict(raw or {})
        ids = str(raw.get("admin_ids", "") or "").replace("，", ",")
        return cls(
            base_url=str(raw.get("base_url", "http://127.0.0.1:8765")).rstrip("/"),
            token=str(raw.get("token", "") or ""),
            timeout=max(3, int(raw.get("timeout", 15) or 15)),
            admin_ids=tuple(x.strip() for x in ids.split(",") if x.strip()),
        )


class MCManagerPlugin(Star):
    def __init__(self, context: Context, config: AstrBotConfig | None = None):
        super().__init__(context)
        self.cfg = Cfg.load(dict(config) if config else None)
        logger.info(f"[{PLUGIN_NAME}] 已加载，接口 {self.cfg.base_url}")

    async def _get(self, path: str, **params) -> dict:
        headers = {"Authorization": f"Bearer {self.cfg.token}"}
        timeout = aiohttp.ClientTimeout(total=self.cfg.timeout)
        async with aiohttp.ClientSession(timeout=timeout, headers=headers) as s:
            async with s.get(self.cfg.base_url + path, params=params) as r:
                text = await r.text()
                if r.status >= 400:
                    raise RuntimeError(f"HTTP {r.status}: {text[:120]}")
                return json.loads(text)

    @filter.command("mc", alias={"服务器"})
    async def cmd_mc(self, event: AstrMessageEvent):
        """查询 Minecraft 服务器，例如：/mc status"""
        payload = _payload(event.message_str)
        if not payload:
            yield _md(event, "## MC 管理\n\n"
                          "- `/mc status` 运行状态\n"
                          "- `/mc plugins` 插件列表\n"
                          "- `/mc config <文件>` 读取配置\n"
                          "- `/mc logs [行数]` 日志尾部\n"
                          "- `/mc players` 在线玩家\n"
                          "- `/mc worlds` 世界信息\n"
                          "- `/mc files [目录]` 目录浏览\n"
                          "- `/mc storage` 世界占用\n"
                          "- `/mc entities` 实体热点区块\n"
                          "- `/mc backups` 备份列表")
            return

        sub, _, rest = payload.partition(" ")
        sub = sub.lower()
        try:
            if sub == "status":
                d = await self._get("/api/status")
                yield _md(event, "## 服务器状态\n\n"
                              f"- 服务端：{d.get('server')}\n"
                              f"- 在线：**{d.get('online')}** / {d.get('max_players')}\n"
                              f"- TPS：{' / '.join(str(x) for x in d.get('tps', []))}\n"
                              f"- 内存：{d.get('memory_used_mb')} / {d.get('memory_max_mb')} MB\n"
                              f"- 模式：`{d.get('mode')}`")
            elif sub == "plugins":
                d = await self._get("/api/plugins")
                lines = [f"## 插件（{d.get('count')}）", ""]
                for p in d.get("plugins", [])[:40]:
                    mark = "✓" if p.get("enabled") else "✗"
                    lines.append(f"- {mark} **{p.get('name')}** `{p.get('version')}`")
                yield _md(event, "\n".join(lines))
            elif sub == "config":
                if not rest.strip():
                    yield _md(event, "用法：`/mc config server.properties`")
                    return
                d = await self._get("/api/config", file=rest.strip())
                yield _md(event, f"## {d.get('file')}\n\n```\n{d.get('content','')[:3000]}\n```")
            elif sub == "logs":
                n = rest.strip() or "60"
                d = await self._get("/api/logs", lines=n)
                body = "\n".join(d.get("lines", []))
                yield _md(event, f"## 日志尾部\n\n```\n{body[-3000:]}\n```")
            elif sub == "players":
                d = await self._get("/api/players")
                lines = [f"## 在线玩家（{d.get('online')}）", ""]
                for p in d.get("players", []):
                    lines.append(f"- {p.get('name')} @ {p.get('world')} ({p.get('x')}, {p.get('y')}, {p.get('z')})")
                yield _md(event, "\n".join(lines))
            elif sub == "worlds":
                d = await self._get("/api/worlds")
                lines = ["## 世界", ""]
                for w in d.get("worlds", []):
                    lines.append(f"- **{w.get('name')}** {w.get('environment')}：玩家 {w.get('players')}，实体 {w.get('entities')}，区块 {w.get('chunks')}")
                yield _md(event, "\n".join(lines))
            elif sub == "storage":
                d = await self._get("/api/storage")
                lines = ["## 世界占用", ""]
                for w in d.get("worlds", []):
                    lines.append(f"- **{w.get('name')}** {w.get('mb')} MB")
                yield _md(event, "\n".join(lines))
            elif sub == "entities":
                d = await self._get("/api/entities")
                lines = ["## 实体热点区块", ""]
                for c in d.get("top", []):
                    lines.append(f"- {c.get('world')} ({c.get('x')}, {c.get('z')})：**{c.get('entities')}** 实体")
                yield _md(event, "\n".join(lines) or "没有超过 20 实体的区块")
            elif sub == "backups":
                d = await self._get("/api/backups")
                lines = [f"## 备份（{d.get('dir')}）", ""]
                for b in d.get("backups", [])[:20]:
                    lines.append(f"- {b.get('name')}（{b.get('mb')} MB）")
                yield _md(event, "\n".join(lines) or "没有备份文件")
            elif sub == "files":
                d = await self._get("/api/files", path=rest.strip())
                lines = [f"## {d.get('path') or '/'}", ""]
                for e in d.get("entries", [])[:50]:
                    lines.append(f"- {'📁' if e.get('dir') else '📄'} {e.get('name')}")
                yield _md(event, "\n".join(lines))
            else:
                yield _md(event, f"未知子命令：{sub}")
        except Exception as exc:
            logger.exception(f"[{PLUGIN_NAME}] 查询失败")
            yield _md(event, f"查询失败：{exc}")


def _payload(message: str) -> str:
    parts = (message or "").strip().split(maxsplit=1)
    return parts[1].strip() if len(parts) > 1 else ""


def _md(event: AstrMessageEvent, text: str, *rows: Comp.ActionRow):
    chain = [Comp.Plain(text), *rows] if rows else [Comp.Plain(text)]
    result = event.chain_result(chain)
    result.use_markdown(True)
    return result