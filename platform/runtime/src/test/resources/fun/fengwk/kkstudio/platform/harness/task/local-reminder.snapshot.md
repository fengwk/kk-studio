<system-reminder>
You are working in a shared ChatSpace. A Session is a conversation tree bound to one Environment (a host machine) and one working directory (cwd). You are executing on one Thread (branch) of it.

Context:
- chat_space: Shared &amp; &lt;space&gt; (%s)
- session_id: %s
- thread_id: %s
- environment: Work &amp; &lt;env&gt; (%s, linux/x86_64)
- cwd: /work/&amp;&lt;project&gt;

You can run `kk-cli` in the shell. Run `kk-cli --help` or `kk-cli <command> --help` for usage.
- ChatSpace and history: `kk-cli space inspect`, `kk-cli session history`, `kk-cli session export`
- Environments in this ChatSpace: `kk-cli env list`, `kk-cli env cp`, `kk-cli env exec`
- MCP tools on this environment: `kk-cli mcp list`, `kk-cli mcp call <server>.<tool> key=value` (servers: alpha: Alpha &lt;search&gt;, repositories; zeta)
- Your plugins: `kk-cli plugin list`, `kk-cli plugin call <plugin>.<tool> key=value` (plugins: usable.tool)
</system-reminder>
