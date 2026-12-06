#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 README 里那张分层架构图（docs/diagrams/architecture.svg）。

只依赖标准库。改图就改下面的坐标与文字，然后：
    python3 scripts/gen-architecture.py
坐标按文本实测宽度算，中文按 1 个字宽、ASCII 按 0.55；改文案不用手工对齐。
"""
# -*- coding: utf-8 -*-

import html
import os

W, H = 1200, 940
FONT = "'PingFang SC','Hiragino Sans GB','Microsoft YaHei','Noto Sans CJK SC',sans-serif"

def tw(s, size):
    return sum(size * (1.0 if ord(c) > 0x2E80 else 0.55) for c in s)

out = []
add = out.append
def esc(s): return html.escape(s, quote=False)

def rect(x, y, w, h, r=10, fill="#fff", stroke="#D9E2EE", sw=1.4, extra=""):
    add(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" fill="{fill}" '
        f'stroke="{stroke}" stroke-width="{sw}" {extra}/>')

def text(x, y, s, size=13, fill="#24384D", anchor="start", weight="400"):
    add(f'<text x="{x}" y="{y}" font-family="{FONT}" font-size="{size}" fill="{fill}" '
        f'text-anchor="{anchor}" font-weight="{weight}">{esc(s)}</text>')

def chip(x, y, label, fill, stroke, size=13, h=34, pad=14):
    w = tw(label, size) + pad * 2
    rect(x, y, w, h, r=7, fill=fill, stroke=stroke, sw=1.2)
    text(x + w / 2, y + h / 2 + size * 0.36, label, size=size, fill="#1F3349", anchor="middle")
    return w

def band(x, y, w, h, title, tag):
    rect(x, y, w, h, r=14, fill="#F7F9FC", stroke="#DDE5F0", sw=1.2)
    text(x + 22, y + 29, title, size=16, fill="#2C4A6E", weight="600")
    text(x + 26 + tw(title, 16), y + 29, tag, size=11.5, fill="#8A99AC")

def arrow(cx, y):
    add(f'<path d="M{cx} {y} l0 11" stroke="#9FB2C6" stroke-width="1.6" fill="none"/>')
    add(f'<path d="M{cx-5} {y+11} l5 7 l5 -7 z" fill="#9FB2C6"/>')

add(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" width="{W}" height="{H}" '
    f'role="img" aria-label="Claw4J 分层架构：入口、接入内核、编排、能力、模型、底座">')
add('<defs><marker id="ah" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6.5" markerHeight="6.5" '
    'orient="auto"><path d="M0 0 L10 5 L0 10 z" fill="#A9B8C9"/></marker></defs>')
rect(0, 0, W, H, r=0, fill="#FFFFFF", stroke="#FFFFFF", sw=0)

# ---------------- 左轨 ----------------
RX, RWd = 28, 148
def rail(y, h, title, items, accent):
    rect(RX, y, RWd, h, r=12, fill="#FFFFFF", stroke=accent, sw=1.4)
    add(f'<rect x="{RX}" y="{y}" width="5" height="{h}" rx="2.5" fill="{accent}"/>')
    text(RX + 18, y + 26, title, size=14, fill=accent, weight="700")
    for i, it in enumerate(items):
        text(RX + 18, y + 52 + i * 24, it, size=12.5, fill="#3B5169")

rail(120, 210, "安全与治理",
     ["准入白名单", "工具可见性", "审批闸 10 分钟", "审计流水", "额度", "敏感词表"], "#C2703D")
rail(346, 186, "可观测",
     ["span 树（一轮一条）", "指标 /actuator", "提示词存档", "质量评分", "日志导出"], "#3E7C8C")

lx = RX + RWd / 2
add(f'<path d="M{lx} 544 l0 330" stroke="#C3CFDC" stroke-width="1.3" stroke-dasharray="4 5"/>')
add(f'<path d="M{lx-4} 874 l4 8 l4 -8 z" fill="#C3CFDC"/>')
text(lx, 910, "每一层都过这两条", size=11.5, fill="#8A99AC", anchor="middle")

# ---------------- 主区 ----------------
X, RW = 196, 976
y = 36

# 1 入口
h = 84
band(X, y, RW, h, "入口", "claw4j-channel · 只做三件事：收进来 · 认出是谁 · 发出去")
cx = X + 22
for it in ["HTTP + SSE", "飞书长连接", "企业微信", "钉钉", "Slack"]:
    cx += chip(cx, y + 44, it, "#EAF2FB", "#BBD3EC") + 10
text(X + RW - 24, y + 67, "通道不保存状态：去重、排队、回执都在下一层", size=12, fill="#6E8199", anchor="end")
arrow(X + RW / 2, y + h); y += h + 22

# 2 接入内核
h = 84
band(X, y, RW, h, "接入内核", "core.channel.kernel · 与通道无关的那部分只有一份")
cx = X + 22
for it in ["认人", "去重 event_id", "认领与租约 5 分钟", "车道排队 60 秒", "回执与失败答复"]:
    cx += chip(cx, y + 44, it, "#EAF6EC", "#BCDCC4") + 10
arrow(X + RW / 2, y + h); y += h + 18

rect(X + 24, y, RW - 48, 32, r=6, fill="#FFFFFF", stroke="#C9D6E6", sw=1.2,
     extra='stroke-dasharray="5 4"')
text(X + RW / 2, y + 21, "AgentPort —— 通道与编排之间唯一的接口：换通道不碰 agent，反之亦然",
     size=12.5, fill="#4A6480", anchor="middle")
arrow(X + RW / 2, y + 32); y += 50

# 3 编排
h = 208
band(X, y, RW, h, "编排", "claw4j-agent · 不认识任何通道，也不认识任何工具类")
chain = ["拦截", "轮边界", "拼提示词", "长期记忆", "脱敏", "语义缓存", "工具循环"]
cx = X + 22
for i, it in enumerate(chain):
    last = i == len(chain) - 1
    w = tw(it, 13.5) + (58 if last else 30)
    rect(cx, y + 46, w, 40, r=8, fill="#FFE7B8" if last else "#FFF3DA",
         stroke="#C98A2B" if last else "#DFA63F", sw=1.3)
    text(cx + w / 2, y + 46 + 25, it, size=13.5, fill="#5A3D0B", anchor="middle")
    if last:
        ax, ay = cx + w - 20, y + 56
        add(f'<path d="M{ax} {ay} a7 7 0 1 1 7 7" stroke="#A9741A" stroke-width="1.4" fill="none"/>')
        add(f'<path d="M{ax+5} {ay+9} l2 -6 l-6 1 z" fill="#A9741A"/>')
    else:
        add(f'<path d="M{cx+w+4} {y+66} l9 0" stroke="#B9A06A" stroke-width="1.5" marker-end="url(#ah)"/>')
    cx += w + 22

text(X + 22, y + 112, "整轮一次：拦截命中就整轮拒答，一个 token 不花；缓存键是整份系统提示词的 SHA-256",
     size=12, fill="#6E8199")
text(X + 22, y + 134, "循环内：工具调用与结果成对落库，模型下一轮看到的与库里的是同一份", size=12, fill="#6E8199")
text(X + 22, y + 172, "旁挂", size=12.5, fill="#8A99AC", weight="600")
cx = X + 62
for it in ["会话与压缩", "子 Agent", "定时任务", "问人", "人设与口径"]:
    cx += chip(cx, y + 154, it, "#F3F0FB", "#CFC6EA") + 8
arrow(X + RW / 2, y + h); y += h + 22

# 4 能力
h = 172
band(X, y, RW, h, "能力", "claw4j-toolaccess · claw4j-rag · claw4j-core")
text(X + 22, y + 56, "工具准入", size=12.5, fill="#3E8E86", weight="700")
cx = X + 96
for it in ["画像筛选 minimal → full", "allow / alsoAllow / deny", "hybrid：关键字 + 向量", "规则置顶", "6 个常驻"]:
    cx += chip(cx, y + 40, it, "#E9F5F4", "#B4D8D4", size=12.5, h=30, pad=12) + 9

bw = (RW - 66) / 2
by = y + 92
rect(X + 22, by, bw, 66, r=10, fill="#FFFFFF", stroke="#DDE5F0", sw=1.1)
text(X + 38, by + 23, "能力来源：对模型都是「工具名 + 参数 Schema」", size=12, fill="#3E8E86", weight="600")
cx = X + 38
for it in ["@Tool", "MCP server", "Skill", "子 Agent"]:
    cx += chip(cx, by + 30, it, "#E9F5F4", "#B4D8D4", size=12, h=26, pad=10) + 7

bx = X + 22 + bw + 22
rect(bx, by, bw, 66, r=10, fill="#FFFFFF", stroke="#DDE5F0", sw=1.1)
text(bx + 16, by + 23, "知识库：召回 25 → 重排 20 → 交给模型 10", size=12, fill="#3E8E86", weight="600")
cx = bx + 16
for it in ["800 token 才硬切", "向量 + BM25", "qwen3-rerank", "每段带出处"]:
    cx += chip(cx, by + 30, it, "#E9F5F4", "#B4D8D4", size=12, h=26, pad=10) + 7
arrow(X + RW / 2, y + h); y += h + 22

# 5 模型
h = 92
band(X, y, RW, h, "模型", "claw4j-model · 目录、路由、失败分类、冷却、用量")
cx = X + 22
for it in ["候选链与降级", "按错误类型决定换不换", "冷却 + 探测节流", "token 计量"]:
    cx += chip(cx, y + 46, it, "#F1EDFA", "#CDC3E8") + 10
text(X + RW - 24, y + 65, "DeepSeek · Qwen", size=13, fill="#5B4B96", anchor="end", weight="600")
arrow(X + RW / 2, y + h); y += h + 22

# 6 底座
h = 100
band(X, y, RW, h, "底座", "一个库、一份缓存、几个目录，没有第六个组件")
cx = X + 22
for it in ["Postgres + pgvector", "Redis Stack（语义缓存）", "磁盘：记忆 · 技能 · 知识库"]:
    cx += chip(cx, y + 42, it, "#E7F2FB", "#B7D2E9") + 10
text(X + 22, y + 92, "迁移不自动跑：V*__*.sql 手动执行；启动期只探「表在不在」，不替你建表",
     size=12, fill="#6E8199")

add("</svg>")
open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                  "docs", "diagrams", "architecture.svg"), "w", encoding="utf-8").write("\n".join(out))
print("ok", y + h, H)
