package com.javaagentharness.observability;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 自包含 HTML 甘特图导出：浏览器打开即可查看横向时间轴、折叠树与错误高亮。
 * <p>
 * 无外部 CDN 依赖，适合离线本地回放。
 */
public final class HtmlGanttExporter implements TraceExporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public Path export(Span rootSpan, Path traceDir, String basename) throws IOException {
        Objects.requireNonNull(rootSpan, "rootSpan");
        Objects.requireNonNull(traceDir, "traceDir");
        Objects.requireNonNull(basename, "basename");

        Files.createDirectories(traceDir);
        Path file = traceDir.resolve(basename + ".html");

        String json = MAPPER.writeValueAsString(rootSpan);
        // 防止 JSON 中的 </script> 提前关闭 script 标签
        String safeJson = json.replace("</", "<\\/");
        String html = TEMPLATE.replace("{{TRACE_JSON}}", safeJson);
        Files.writeString(file, html, StandardCharsets.UTF_8);
        return file;
    }

    private static final String TEMPLATE = """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
            <meta charset="UTF-8"/>
            <meta name="viewport" content="width=device-width, initial-scale=1"/>
            <title>JavaAgentHarness Trace</title>
            <style>
            :root {
              --bg: #0f1419;
              --panel: #1a2332;
              --border: #2d3a4d;
              --text: #e7ecf3;
              --muted: #8b9bb4;
              --accent: #3b82f6;
              --llm: #3b82f6;
              --tool: #22c55e;
              --turn: #64748b;
              --root: #a78bfa;
              --compact: #f59e0b;
              --err: #ef4444;
              --bar-bg: #243044;
            }
            * { box-sizing: border-box; }
            body {
              margin: 0; padding: 0;
              font-family: "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
              background: var(--bg); color: var(--text);
              font-size: 13px;
            }
            header {
              padding: 16px 20px;
              border-bottom: 1px solid var(--border);
              background: var(--panel);
              position: sticky; top: 0; z-index: 10;
            }
            header h1 { margin: 0 0 8px; font-size: 16px; font-weight: 600; }
            .stats { display: flex; flex-wrap: wrap; gap: 12px 20px; color: var(--muted); }
            .stats strong { color: var(--text); font-weight: 600; }
            .stats .err strong { color: var(--err); }
            .toolbar {
              display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; align-items: center;
            }
            .toolbar input[type=search] {
              flex: 1; min-width: 180px; max-width: 360px;
              background: var(--bg); border: 1px solid var(--border); color: var(--text);
              border-radius: 6px; padding: 6px 10px; outline: none;
            }
            .toolbar input:focus { border-color: var(--accent); }
            .toolbar label { display: flex; align-items: center; gap: 4px; color: var(--muted); cursor: pointer; }
            .toolbar button {
              background: var(--bg); border: 1px solid var(--border); color: var(--text);
              border-radius: 6px; padding: 6px 10px; cursor: pointer;
            }
            .toolbar button:hover { border-color: var(--accent); }
            main { padding: 12px 16px 40px; }
            .row {
              display: grid;
              grid-template-columns: minmax(220px, 32%) 1fr 72px;
              gap: 8px;
              align-items: center;
              min-height: 28px;
              padding: 2px 0;
              border-bottom: 1px solid transparent;
            }
            .row:hover { background: rgba(255,255,255,0.03); }
            .row.hidden { display: none; }
            .label {
              display: flex; align-items: center; gap: 4px;
              overflow: hidden; white-space: nowrap; text-overflow: ellipsis;
              font-family: ui-monospace, "Cascadia Code", Consolas, monospace;
              font-size: 12px;
            }
            .toggle {
              width: 16px; height: 16px; flex-shrink: 0;
              border: none; background: transparent; color: var(--muted);
              cursor: pointer; padding: 0; font-size: 10px;
            }
            .toggle.empty { visibility: hidden; }
            .name { overflow: hidden; text-overflow: ellipsis; }
            .name.error { color: var(--err); }
            .track {
              position: relative; height: 18px;
              background: var(--bar-bg); border-radius: 3px; overflow: hidden;
            }
            .bar {
              position: absolute; top: 2px; bottom: 2px;
              border-radius: 2px; min-width: 2px;
              opacity: 0.9;
            }
            .bar.llm { background: var(--llm); }
            .bar.tool { background: var(--tool); }
            .bar.turn { background: var(--turn); }
            .bar.root { background: var(--root); }
            .bar.compact { background: var(--compact); }
            .bar.error { background: var(--err); }
            .dur {
              text-align: right; color: var(--muted);
              font-variant-numeric: tabular-nums;
              font-family: ui-monospace, Consolas, monospace;
              font-size: 11px;
            }
            .detail {
              grid-column: 1 / -1;
              margin: 0 0 8px 24px;
              padding: 8px 10px;
              background: var(--panel);
              border: 1px solid var(--border);
              border-radius: 6px;
              display: none;
              font-size: 12px;
              color: var(--muted);
              white-space: pre-wrap;
              word-break: break-all;
            }
            .detail.open { display: block; }
            .legend {
              display: flex; gap: 14px; margin-top: 8px; color: var(--muted); font-size: 12px;
            }
            .legend span::before {
              content: ""; display: inline-block; width: 10px; height: 10px;
              border-radius: 2px; margin-right: 4px; vertical-align: -1px;
            }
            .legend .l-root::before { background: var(--root); }
            .legend .l-llm::before { background: var(--llm); }
            .legend .l-tool::before { background: var(--tool); }
            .legend .l-compact::before { background: var(--compact); }
            .legend .l-err::before { background: var(--err); }
            </style>
            </head>
            <body>
            <header>
              <h1>JavaAgentHarness Trace Replay</h1>
              <div class="stats" id="stats"></div>
              <div class="legend">
                <span class="l-root">Agent</span>
                <span class="l-llm">LLM</span>
                <span class="l-tool">Tool</span>
                <span class="l-compact">压缩</span>
                <span class="l-err">Error</span>
              </div>
              <div class="toolbar">
                <input type="search" id="q" placeholder="按名称过滤…"/>
                <label><input type="checkbox" id="errorsOnly"/> 仅错误</label>
                <label><input type="checkbox" id="slowOnly"/> 仅慢 Span (≥100ms)</label>
                <button type="button" id="expandAll">全部展开</button>
                <button type="button" id="collapseAll">全部折叠</button>
              </div>
            </header>
            <main id="main"></main>
            <script type="application/json" id="trace-data">{{TRACE_JSON}}</script>
            <script>
            const root = JSON.parse(document.getElementById('trace-data').textContent);
            const rootStart = Date.parse(root.start_time);
            const totalMs = Math.max(root.duration_ms || 1, 1);

            function kindOf(name) {
              if (!name) return 'turn';
              if (name.startsWith('Tool.')) return 'tool';
              if (name.startsWith('LLM.')) return 'llm';
              if (name.startsWith('Context.')) return 'compact';
              if (name === 'Agent.Run') return 'root';
              return 'turn';
            }

            function isError(s) {
              return s.status === 'ERROR' || s.status === 'error' || (s.attributes && s.attributes.error);
            }

            function flatten(span, depth, parentCollapsed, out) {
              const start = Date.parse(span.start_time);
              const offset = Math.max(0, start - rootStart);
              const dur = span.duration_ms || 0;
              const id = span.span_id || (out.length + '');
              const kids = span.children || [];
              out.push({
                id, span, depth, parentCollapsed,
                offset, dur,
                kind: kindOf(span.name),
                error: isError(span),
                hasKids: kids.length > 0,
                collapsed: depth > 1
              });
              for (const c of kids) {
                flatten(c, depth + 1, parentCollapsed || depth > 1, out);
              }
              return out;
            }

            const rows = flatten(root, 0, false, []);
            const byId = Object.fromEntries(rows.map(r => [r.id, r]));

            function countAll(span) {
              let n = 1, e = isError(span) ? 1 : 0;
              let tokens = 0, cost = 0;
              const a = span.attributes || {};
              if (typeof a.prompt_tokens === 'number') tokens += a.prompt_tokens;
              if (typeof a.completion_tokens === 'number') tokens += a.completion_tokens;
              if (typeof a.estimated_cost === 'number') cost += a.estimated_cost;
              for (const c of (span.children || [])) {
                const sub = countAll(c);
                n += sub.n; e += sub.e; tokens += sub.tokens; cost += sub.cost;
              }
              return { n, e, tokens, cost };
            }

            const summary = countAll(root);
            const attrs = root.attributes || {};
            function pct(v) {
              return (v * 100).toFixed(1) + '%';
            }
            let observe = '';
            if (attrs.compaction_count) {
              observe += `<span>压缩 <strong>${attrs.compaction_count}</strong> 次 · 节省 <strong>${attrs.compaction_tokens_saved}</strong> tk</span>`;
            }
            if (typeof attrs.last_tool_definition_share === 'number') {
              observe += `<span>工具定义占比 <strong>${pct(attrs.last_tool_definition_share)}</strong></span>`;
            }
            if (typeof attrs.tool_calls === 'number' && attrs.tool_calls > 0) {
              const denied = attrs.permission_denials || 0;
              const rate = typeof attrs.intercept_rate === 'number' ? '（' + pct(attrs.intercept_rate) + '）' : '';
              observe += `<span>权限拦截 <strong>${denied}</strong>/${attrs.tool_calls}${rate}</span>`;
            }
            const cost = typeof attrs.estimated_cost_usd === 'number' ? attrs.estimated_cost_usd : summary.cost;
            document.getElementById('stats').innerHTML =
              `<span>Trace <strong>${(root.trace_id || '').slice(0, 12)}…</strong></span>` +
              `<span>总耗时 <strong>${fmtMs(totalMs)}</strong></span>` +
              `<span>Span <strong>${summary.n}</strong></span>` +
              `<span class="${summary.e ? 'err' : ''}">错误 <strong>${summary.e}</strong></span>` +
              (summary.tokens ? `<span>Tokens <strong>${summary.tokens}</strong></span>` : '') +
              (cost ? `<span>费用 <strong>$${cost.toFixed(6)}</strong></span>` : '') +
              observe;

            function fmtMs(ms) {
              if (ms < 1000) return ms + 'ms';
              if (ms < 60000) return (ms / 1000).toFixed(2) + 's';
              return (ms / 60000).toFixed(2) + 'm';
            }

            function ancestorCollapsed(rowIndex) {
              const row = rows[rowIndex];
              let needDepth = row.depth - 1;
              for (let i = rowIndex - 1; i >= 0 && needDepth >= 0; i--) {
                if (rows[i].depth === needDepth) {
                  if (rows[i].collapsed) return true;
                  needDepth--;
                }
              }
              return false;
            }

            const main = document.getElementById('main');

            function render() {
              const q = document.getElementById('q').value.trim().toLowerCase();
              const errorsOnly = document.getElementById('errorsOnly').checked;
              const slowOnly = document.getElementById('slowOnly').checked;
              main.innerHTML = '';

              rows.forEach((row, idx) => {
                if (ancestorCollapsed(idx)) return;
                const name = row.span.name || '';
                if (q && !name.toLowerCase().includes(q)) return;
                if (errorsOnly && !row.error) return;
                if (slowOnly && row.dur < 100) return;

                const el = document.createElement('div');
                el.className = 'row';
                el.dataset.id = row.id;

                const label = document.createElement('div');
                label.className = 'label';
                label.style.paddingLeft = (row.depth * 14) + 'px';

                const toggle = document.createElement('button');
                toggle.type = 'button';
                toggle.className = 'toggle' + (row.hasKids ? '' : ' empty');
                toggle.textContent = row.collapsed ? '▶' : '▼';
                if (row.hasKids) {
                  toggle.onclick = (ev) => {
                    ev.stopPropagation();
                    row.collapsed = !row.collapsed;
                    render();
                  };
                }
                label.appendChild(toggle);

                const nameEl = document.createElement('span');
                nameEl.className = 'name' + (row.error ? ' error' : '');
                nameEl.textContent = name;
                nameEl.title = name;
                label.appendChild(nameEl);

                const track = document.createElement('div');
                track.className = 'track';
                const bar = document.createElement('div');
                bar.className = 'bar ' + (row.error ? 'error' : row.kind);
                const left = Math.min(100, (row.offset / totalMs) * 100);
                const width = Math.max(0.15, Math.min(100 - left, (row.dur / totalMs) * 100));
                bar.style.left = left + '%';
                bar.style.width = width + '%';
                bar.title = `${name}\\n${fmtMs(row.dur)} @ +${fmtMs(row.offset)}`;
                track.appendChild(bar);

                const dur = document.createElement('div');
                dur.className = 'dur';
                dur.textContent = fmtMs(row.dur);

                el.appendChild(label);
                el.appendChild(track);
                el.appendChild(dur);

                const detail = document.createElement('div');
                detail.className = 'detail';
                const parts = [];
                parts.push('span_id: ' + (row.span.span_id || ''));
                if (row.span.start_time) parts.push('start: ' + row.span.start_time);
                if (row.span.end_time) parts.push('end: ' + row.span.end_time);
                if (row.span.error_message) parts.push('error: ' + row.span.error_message);
                if (row.span.attributes) {
                  for (const [k, v] of Object.entries(row.span.attributes)) {
                    parts.push(k + ': ' + JSON.stringify(v));
                  }
                }
                detail.textContent = parts.join('\\n');

                el.onclick = () => detail.classList.toggle('open');

                main.appendChild(el);
                main.appendChild(detail);
              });
            }

            document.getElementById('q').addEventListener('input', render);
            document.getElementById('errorsOnly').addEventListener('change', render);
            document.getElementById('slowOnly').addEventListener('change', render);
            document.getElementById('expandAll').onclick = () => {
              rows.forEach(r => { r.collapsed = false; });
              render();
            };
            document.getElementById('collapseAll').onclick = () => {
              rows.forEach(r => { if (r.hasKids && r.depth >= 1) r.collapsed = true; });
              render();
            };

            render();
            </script>
            </body>
            </html>
            """;
}
