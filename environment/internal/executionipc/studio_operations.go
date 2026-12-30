package executionipc

import (
	"maps"
	"slices"
)

// ExecutionSyntax describes the public subject-first argument grammar. A trailing ?
// makes a subject or option optional. Options are name:TYPE pairs.
type ExecutionSyntax struct {
	Subject string
	Options string
	Summary string
}

var studioSyntax = map[string]ExecutionSyntax{
	"space.show":           {"", "", "Show your current space and public location."},
	"space.list":           {"SPACE_TARGET?", "from:ID? limit:LIMIT?", "List collections, or the direct children of a collection, group or session."},
	"space.info":           {"ID", "", "Show a visible resource found with space list or find."},
	"space.find":           {"NAME", "in:SPACE_TARGET? from:ID? limit:LIMIT?", "Find visible resources by name."},
	"user.info":            {"", "", "Show your own resource scope."},
	"user.list":            {"USER_TARGET?", "from:ID? limit:LIMIT?", "List personal collections, or the agents or environments you own."},
	"user.inspect":         {"ID", "", "Inspect one of your own resources."},
	"user.find":            {"NAME", "in:USER_TARGET? from:ID? limit:LIMIT?", "Find your own resources by name."},
	"group.create":         {"", "name:NAME parent:PARENT?", "Create a folder (default parent: root)."},
	"group.rename":         {"ID", "name:NAME expect-name:NAME", "Rename a folder if its original name still matches."},
	"group.move":           {"ID", "to:PARENT expect-parent:PARENT before:ID? after:ID?", "Move or reorder a folder. Use at most one of --before and --after."},
	"group.remove":         {"ID", "", "Remove an empty folder."},
	"session.create":       {"", "title:TEXT agent:ID environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID?", "Create a session and its main thread without sending a message. Default parent: root."},
	"session.rename":       {"ID", "title:TEXT expect-title:TEXT", "Rename a session if its original title still matches."},
	"session.move":         {"ID", "to:PARENT expect-parent:PARENT before:ID? after:ID?", "Move or reorder a session. Use at most one of --before and --after."},
	"session.remove":       {"ID", "", "Move a session to the trash without deleting host files."},
	"session.fork":         {"ID", "at:ID title:TEXT environment:ID workspace-mode:MODE cwd:ABS_PATH? parent:PARENT? key:UUID?", "Fork a thread at an entry from thread history into a new session."},
	"session.export":       {"ID?", "", "Export the current or specified public session."},
	"trash.list":           {"", "from:ID? limit:LIMIT?", "List removed sessions (space Owner only)."},
	"trash.restore":        {"ID", "to:PARENT", "Restore a removed session to the specified folder (space Owner only)."},
	"trash.delete":         {"ID", "confirmation:TOKEN?", "Permanently delete a removed session; requires space Owner and explicit user confirmation."},
	"thread.status":        {"ID?", "", "Show current status, history head and active control of a public thread."},
	"thread.history":       {"ID?", "from:ID? around:ID? limit:LIMIT? detail:SWITCH?", "Read the latest visible history. --from and --around are mutually exclusive."},
	"thread.search":        {"QUERY", "in:THREAD_SCOPE? from:ID? limit:LIMIT?", "Search visible messages (default: current public thread)."},
	"thread.settings":      {"ID?", "", "Show available agents and model settings for a public thread."},
	"thread.jobs":          {"ID?", "", "List jobs of a public thread."},
	"thread.interactions":  {"ID?", "cursor:CURSOR?", "List pending approvals and questions for a public thread. When hasMore is true, pass nextCursor as --cursor to continue."},
	"thread.send":          {"ID", "message:MESSAGE control:ID? head:ID? agent:ID? model:TEXT? attachments:IDS? key:UUID?", "Start with --head and --agent, or append with --control. Returns a delivery receipt, not a reply. Get the head or control from thread status."},
	"thread.wait":          {"ID", "key:UUID timeout:SECONDS?", "Check delivery by receipt key, not the reply (timeout: 0–15 seconds, default 10)."},
	"thread.branch":        {"ID", "at:ID name:NAME message:MESSAGE key:UUID?", "Create a public branch at an entry from thread history and send the first message."},
	"thread.merge":         {"", "from:ID to:ID from-head:ID to-head:ID message:MESSAGE key:UUID?", "Submit a merge between distinct threads of one managed session. May start model work."},
	"thread.compact":       {"ID", "head:ID", "Request compaction of an idle public thread. May invoke the model."},
	"thread.stop":          {"ID", "control:ID key:UUID?", "Request stop of a specific active control. Does not guarantee process exit."},
	"thread.abandon":       {"ID", "execution:ID expect-version:VERSION", "Stop waiting for exit confirmation. Does not imply process exit."},
	"thread.yolo":          {"ID", "enabled:BOOL expect-version:VERSION", "Request a YOLO setting change; does not grant permissions."},
	"thread.cancel-job":    {"ID", "control:ID job:ID", "Request cancellation of a specific job from thread jobs."},
	"thread.approve":       {"ID", "interaction:ID key:UUID?", "Approve a pending tool request of another agent; cannot approve your own."},
	"thread.deny":          {"ID", "interaction:ID key:UUID?", "Deny a pending tool request."},
	"thread.answer":        {"ID", "interaction:ID answers:ANSWERS key:UUID?", "Submit answers to a pending questionnaire."},
	"thread.decline":       {"ID", "interaction:ID key:UUID?", "Decline a pending questionnaire."},
	"workspace.inspect":    {"ID?", "", "Show the directory and checkpoint availability without changing files."},
	"workspace.checkpoint": {"ID?", "entry:ID", "Look up the saved version for an entry from thread history; does not create a snapshot."},
	"workspace.diff":       {"ID?", "from:ID to:ID", "Compare two saved entries from thread history, not Git commit IDs."},
	"workspace.rebuild":    {"ID", "confirmation:TOKEN?", "Rebuild a broken managed baseline from current files; requires explicit user confirmation."},
	"schedule.list":        {"", "limit:LIMIT? from:ID?", "List schedules in the current space."},
	"schedule.info":        {"ID", "", "Show a schedule and its current version."},
	"schedule.create":      {"", "title:TEXT message:MESSAGE enabled:BOOL? trigger:JSON time-zone:TEXT agent:ID target:TARGET thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH? key:UUID?", "Create a schedule. Trigger is the Web trigger JSON object."},
	"schedule.modify":      {"ID", "expect-version:VERSION title:TEXT? message:MESSAGE? trigger:JSON? time-zone:TEXT? agent:ID? target:TARGET? thread:ID? parent:PARENT? environment:ID? workspace-mode:MODE? cwd:ABS_PATH?", "Update specified schedule settings if its version still matches."},
	"schedule.enable":      {"ID", "expect-version:VERSION", "Enable a schedule if its version still matches."},
	"schedule.disable":     {"ID", "expect-version:VERSION", "Disable a schedule if its version still matches."},
	"schedule.remove":      {"ID", "expect-version:VERSION", "Remove a schedule if its version still matches."},
}

func StudioExecutionOperations() []string {
	return slices.Sorted(maps.Keys(studioSyntax))
}

// StudioExecutionSyntax returns the syntax for operations forwarded to Studio unchanged.
func StudioExecutionSyntax(operation string) (ExecutionSyntax, bool) {
	spec, ok := studioSyntax[operation]
	return spec, ok
}
