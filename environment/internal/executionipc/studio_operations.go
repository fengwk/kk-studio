package executionipc

import (
	"maps"
	"slices"
)

// ExecutionSyntax describes the public subject-first argument grammar. A trailing ?
// makes a subject or option optional. Options are name:TYPE pairs.
type ExecutionSyntax struct {
	Path    string
	Subject string
	Options string
	Summary string
}

var studioSyntax = buildStudioSyntax()

func buildStudioSyntax() map[string]ExecutionSyntax {
	specs := map[string]ExecutionSyntax{
		"cli.capabilities":          {"", "", "", "Internal execution capabilities."},
		"user.show":                 {"user profile show", "", "", "Show the current execution user’s ID and username."},
		"user.space.list":           {"user space list", "", "", "List spaces you belong to."},
		"user.space.create":         {"user space create", "", "name:NAME", "Create a space you own."},
		"user.provider.models":      {"user provider models", "ID", "", "List models offered by your provider."},
		"user.skill-package.update": {"user skill-package update", "ID", "expect-version:VERSION", "Update your skill package to a fixed Git revision."},
		"user.agent.share":          {"user agent share", "ID", "user:ID", "Share your agent with a user."},
		"user.agent.unshare":        {"user agent unshare", "ID", "user:ID", "Revoke a user's access to your agent."},
		"user.environment.share":    {"user environment share", "ID", "user:ID confirmation:UUID?", "Share your environment with a user."},
		"user.environment.unshare":  {"user environment unshare", "ID", "user:ID", "Revoke a user's access to your environment."},
		"user.environment.sync":     {"user environment sync", "ID", "", "Synchronize your environment configuration."},
		"user.environment.logs":     {"user environment logs", "ID", "", "Read logs for your environment."},
		"user.plugin.list":          {"user plugin list", "", "", "List your plugins."},
		"user.plugin.show":          {"user plugin show", "TEXT", "", "Show plugin configuration by plugin key."},
		"user.plugin.edit":          {"user plugin edit", "TEXT", "data:JSON expect-version:VERSION", "Edit your plugin configuration."},
		"user.plugin.enable":        {"user plugin enable", "TEXT", "expect-version:VERSION", "Enable a plugin for your account."},
		"user.plugin.disable":       {"user plugin disable", "TEXT", "expect-version:VERSION", "Disable a plugin for your account."},
		"schedule.list":             {"user schedule list", "", "limit:LIMIT? from:ID?", "List schedules in the current account."},
		"schedule.info":             {"user schedule show", "ID", "", "Show a schedule and its current version."},
		"schedule.create":           {"user schedule create", "", "title:TEXT message:MESSAGE enabled:BOOL? trigger:JSON time-zone:TEXT agent:ID target:TARGET thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH? key:UUID? space:ID?", "Create a schedule. Trigger is the Web trigger JSON object."},
		"schedule.modify":           {"user schedule edit", "ID", "expect-version:VERSION title:TEXT? message:MESSAGE? trigger:JSON? time-zone:TEXT? agent:ID? target:TARGET? thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH? space:ID?", "Update specified schedule settings if its version still matches."},
		"schedule.enable":           {"user schedule enable", "ID", "expect-version:VERSION", "Enable a schedule if its version still matches."},
		"schedule.disable":          {"user schedule disable", "ID", "expect-version:VERSION", "Disable a schedule if its version still matches."},
		"schedule.remove":           {"user schedule delete", "ID", "expect-version:VERSION confirmation:UUID?", "Remove a schedule if its version still matches."},
		"schedule.run":              {"user schedule run", "ID", "key:UUID", "Run a schedule using an explicit request key."},
		"schedule.history":          {"user schedule history", "ID", "from:ID? limit:LIMIT?", "List runs of a schedule."},
		"space.show":                {"space profile show", "ID?", "", "Show the current or specified space."},
		"space.rename":              {"space profile rename", "ID", "name:NAME expect-version:VERSION", "Rename a space you own."},
		"space.transfer":            {"space profile transfer", "ID", "user:ID expect-version:VERSION confirmation:UUID?", "Transfer ownership to an enabled member."},
		"space.delete":              {"space profile delete", "ID", "expect-version:VERSION confirmation:UUID?", "Preview deletion or submit a user confirmation."},
		"space.member.list":         {"space member list", "", "space:ID?", "List members of the current or specified space."},
		"space.member.add":          {"space member add", "ID", "space:ID?", "Add a user to the current or specified space."},
		"space.member.remove":       {"space member remove", "ID", "space:ID?", "Remove a user from the current or specified space."},
		"space.list":                {"space tree list", "ID?", "space:ID? from:ID? limit:LIMIT?", "List children of a folder or the space root."},
		"folder.show":               {"space folder show", "ID", "space:ID?", "Show a folder by ID."},
		"folder.create":             {"space folder create", "", "name:NAME parent:PARENT? space:ID?", "Create a folder (default parent: root)."},
		"folder.rename":             {"space folder rename", "ID", "name:NAME expect-name:NAME space:ID?", "Rename a folder if its original name still matches."},
		"folder.move":               {"space folder move", "ID", "to:PARENT expect-parent:PARENT before:ID? after:ID? space:ID?", "Move or reorder a folder. Use at most one of --before and --after."},
		"session.show":              {"space session show", "ID", "space:ID?", "Show a session by ID."},
		"session.create":            {"space session create", "", "title:TEXT agent:ID environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID? space:ID?", "Create a session and its first branch without sending a message. Default parent: root."},
		"session.rename":            {"space session rename", "ID", "title:TEXT expect-title:TEXT space:ID?", "Rename a session if its original title still matches."},
		"session.move":              {"space session move", "ID", "to:PARENT expect-parent:PARENT before:ID? after:ID? space:ID?", "Move or reorder a session. Use at most one of --before and --after."},
		"folder.remove":             {"space folder delete", "ID", "space:ID? confirmation:UUID?", "Remove an empty folder."},
		"thread.list":               {"thread branch list", "ID?", "", "List public branches of a session."},
		"thread.status":             {"thread branch show", "ID?", "", "Show current status, history head and active control of a public thread."},
		"thread.branch":             {"thread branch create", "ID", "at:ID name:NAME message:MESSAGE key:UUID?", "Create a public branch at an entry from branch history and send the first message."},
		"session.fork":              {"thread branch fork", "ID", "at:ID title:TEXT environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID?", "Fork a thread at an entry from branch history into a new session."},
		"thread.rename":             {"thread branch rename", "ID", "name:NAME expect-name:NAME", "Rename a branch if its original name still matches."},
		"thread.delete":             {"thread branch delete", "ID", "confirmation:UUID?", "Preview deletion or submit a user confirmation."},
		"thread.send":               {"thread message send", "ID", "message:MESSAGE control:ID? head:ID? agent:ID? model:TEXT? attachments:IDS? key:UUID?", "Start with --head and --agent, or append with --control. Returns a delivery receipt, not a reply. Get the head or control from the branch state."},
		"thread.history":            {"thread history list", "ID?", "from:ID? around:ID? limit:LIMIT? detail:SWITCH?", "Read the latest visible history. --from and --around are mutually exclusive."},
		"thread.search":             {"thread history search", "QUERY", "in:THREAD_SCOPE? from:ID? limit:LIMIT?", "Search visible messages (default: current public thread)."},
		"session.export":            {"thread history export", "ID?", "", "Export the current or specified public branch."},
		"thread.compact":            {"thread history compact", "ID", "head:ID", "Request compaction of an idle public thread. May invoke the model."},
		"thread.jobs":               {"thread job list", "ID?", "", "List jobs of a public thread."},
		"thread.cancel-job":         {"thread job cancel", "ID", "control:ID job:ID", "Request cancellation of a specific job from the job list."},
		"thread.interactions":       {"thread interaction list", "ID?", "cursor:CURSOR?", "List pending approvals and questions for a public thread. When hasMore is true, pass nextCursor as --cursor to continue."},
		"thread.execution":          {"thread execution show", "ID?", "", "Show the execution state of a branch."},
		"thread.wait":               {"thread execution wait", "ID", "key:UUID timeout:SECONDS?", "Check delivery by receipt key, not the reply (timeout: 0–15 seconds, default 10)."},
		"thread.stop":               {"thread execution stop", "ID", "control:ID key:UUID?", "Request stop of a specific active control. Does not guarantee process exit."},
		"thread.abandon":            {"thread execution abandon", "ID", "execution:ID expect-version:VERSION", "Stop waiting for exit confirmation. Does not imply process exit."},
		"thread.agents":             {"thread agent list", "ID?", "", "List agents available to the branch."},
		"thread.agent":              {"thread agent show", "ID?", "", "Show the agent selected for the branch."},
		"thread.models":             {"thread model list", "ID?", "", "List models available to the branch."},
		"thread.model":              {"thread model show", "ID?", "", "Show the model selected for the branch."},
		"thread.approve":            {"thread interaction approve", "ID", "interaction:ID key:UUID?", "Approve a pending tool request of another agent; cannot approve your own."},
		"thread.deny":               {"thread interaction deny", "ID", "interaction:ID key:UUID?", "Deny a pending tool request."},
		"thread.answer":             {"thread interaction answer", "ID", "interaction:ID answers:ANSWERS key:UUID?", "Submit answers to a pending questionnaire."},
		"thread.decline":            {"thread interaction decline", "ID", "interaction:ID key:UUID?", "Decline a pending questionnaire."},
		"workspace.inspect":         {"thread workspace show", "ID?", "", "Show the directory and checkpoint availability without changing files."},
		"workspace.checkpoint":      {"thread workspace checkpoint", "ID?", "entry:ID", "Look up the saved version for an entry from branch history; does not create a snapshot."},
		"workspace.diff":            {"thread workspace diff", "ID?", "from:ID to:ID", "Compare two saved entries from branch history, not Git commit IDs."},
		"workspace.rebuild":         {"thread workspace rebuild", "ID", "confirmation:TOKEN?", "Rebuild a broken managed baseline from current files; requires explicit user confirmation."},
		"workspace.compare":         {"thread workspace compare", "ID", "head:ID", "Read history and file inventory at a fixed entry."},
		"environment.list":          {"environment list", "", "", "List available environments."},
		"environment.show":          {"environment show", "ID", "", "Show an available environment by ID."},
	}
	for _, resource := range []string{"agent", "environment", "provider", "model", "model-group", "skill-package", "mcp"} {
		op := "user." + resource + "."
		path := "user " + resource + " "
		specs[op+"list"] = ExecutionSyntax{path + "list", "", "", "List your " + resource + " configurations."}
		specs[op+"show"] = ExecutionSyntax{path + "show", "ID", "", "Show your " + resource + " configuration."}
		specs[op+"create"] = ExecutionSyntax{path + "create", "", "data:JSON", "Create your " + resource + " configuration."}
		specs[op+"edit"] = ExecutionSyntax{path + "edit", "ID", "data:JSON expect-version:VERSION", "Edit your " + resource + " configuration."}
		specs[op+"delete"] = ExecutionSyntax{path + "delete", "ID", "expect-version:VERSION confirmation:UUID?", "Delete your " + resource + " configuration."}
	}
	return specs
}

func StudioExecutionOperations() []string {
	return slices.Sorted(maps.Keys(studioSyntax))
}

// StudioExecutionSyntax returns the syntax for operations forwarded to Studio unchanged.
func StudioExecutionSyntax(operation string) (ExecutionSyntax, bool) {
	spec, ok := studioSyntax[operation]
	return spec, ok
}
