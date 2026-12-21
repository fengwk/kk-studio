package skills

import "time"

const (
	maxRequestBytes   = 1 << 20
	maxManifestBytes  = 1 << 20
	maxSkillBytes     = 16 << 20
	maxSourceDownload = 64 << 20
	maxSourceUnpacked = 128 << 20
	maxSourceFiles    = 4096
	maxSourceDepth    = 12
	maxSkillMDBytes   = 64 << 10
	maxAddSkills      = 32
	maxSkillEntries   = 512
	maxSkills         = 128
	maxNameRunes      = 128
	maxPathBytes      = 1024
	maxComponentBytes = 255
	previewTimeout    = 30 * time.Second
	writeTimeout      = 120 * time.Second
	lockWaitTimeout   = 10 * time.Second
	maxHTTPRedirects  = 5
	maxRemoteRefCount = 4096
	maxTagPeelDepth   = 8
	manifestFileName  = "skills.json"
	skillsDirName     = "skills"
	workSkillsDirName = ".work/skills"
	txnDirName        = ".skills-txn"
	txnIntentFileName = "intent.json"
	txnVersion        = 1
)

// Status values returned in Result.Items.
const (
	StatusAvailable = "available"
	StatusInstalled = "installed"
	StatusLocal     = "local"
	StatusModified  = "modified"
	StatusMissing   = "missing"
	StatusInvalid   = "invalid"
	StatusCurrent   = "current"
	StatusUpdate    = "update"
	StatusRemoved   = "removed"
)
