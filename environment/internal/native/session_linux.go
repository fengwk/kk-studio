//go:build linux

package native

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

type sessionMember struct {
	PID      int
	Parent   int
	Session  int
	Identity string
	State    string
	Threads  int
}

func (m sessionMember) isLive() bool {
	return m.Threads > 1 || (m.State != "Z" && m.State != "X" && m.State != "x")
}

func allProcessMembers() ([]sessionMember, error) { return linuxProcessMembers() }

func sessionMembers(sid int) ([]sessionMember, error) {
	all, err := linuxProcessMembers()
	if err != nil {
		return nil, err
	}
	members := make([]sessionMember, 0)
	for _, member := range all {
		if member.Session == sid {
			members = append(members, member)
		}
	}
	return members, nil
}

type linuxProcessSnapshotAPI struct {
	readDir  func(string) ([]os.DirEntry, error)
	readFile func(string) ([]byte, error)
}

func linuxProcessMembers() ([]sessionMember, error) {
	return linuxProcessMembersWithAPI("/proc", linuxProcessSnapshotAPI{readDir: os.ReadDir, readFile: os.ReadFile})
}

func linuxProcessMembersWithAPI(root string, api linuxProcessSnapshotAPI) ([]sessionMember, error) {
	entries, err := api.readDir(root)
	if err != nil {
		return nil, err
	}
	members := make([]sessionMember, 0, len(entries))
	for _, entry := range entries {
		pid, err := strconv.Atoi(entry.Name())
		if err != nil || pid <= 0 {
			continue
		}
		data, err := api.readFile(filepath.Join(root, entry.Name(), "stat"))
		if errors.Is(err, os.ErrNotExist) || errors.Is(err, unix.ESRCH) {
			continue
		}
		if err != nil {
			return nil, fmt.Errorf("cannot inspect process scope member %d: %w", pid, err)
		}
		fields := fieldsAfterComm(string(data))
		if len(fields) <= 19 {
			return nil, fmt.Errorf("cannot inspect process scope member %d", pid)
		}
		parent, parentErr := strconv.Atoi(fields[1])
		processSession, sessionErr := strconv.Atoi(fields[3])
		threads, threadsErr := strconv.Atoi(fields[17])
		start, identityErr := strconv.ParseUint(fields[19], 10, 64)
		if parentErr != nil || sessionErr != nil || threadsErr != nil || identityErr != nil {
			return nil, fmt.Errorf("cannot inspect process scope member %d", pid)
		}
		members = append(members, sessionMember{PID: pid, Parent: parent, Session: processSession, Identity: strconv.FormatUint(start, 10), State: fields[0], Threads: threads})
	}
	return members, nil
}

func directChildren(ownerPID int, excludedPIDs []int) ([]sessionMember, error) {
	all, err := linuxProcessMembers()
	if err != nil {
		return nil, err
	}
	return directChildrenFromSnapshot(ownerPID, excludedPIDs, all), nil
}

func directChildrenFromSnapshot(ownerPID int, excludedPIDs []int, all []sessionMember) []sessionMember {
	excluded := make(map[int]struct{}, len(excludedPIDs))
	for _, pid := range excludedPIDs {
		excluded[pid] = struct{}{}
	}
	children := make([]sessionMember, 0)
	for _, member := range all {
		if member.Parent != ownerPID {
			continue
		}
		if _, ok := excluded[member.PID]; ok {
			continue
		}
		children = append(children, member)
	}
	sort.Slice(children, func(i, j int) bool { return children[i].PID < children[j].PID })
	return children
}

func convergeAdoptedChildren(ctx context.Context, ownerPID int, grace time.Duration, excludedPIDs []int) error {
	ownerSession, err := unix.Getsid(ownerPID)
	if err != nil {
		return fmt.Errorf("cannot inspect adopted-child owner session: %w", err)
	}
	deadline := time.NewTimer(scopeConvergenceBudget(grace))
	defer deadline.Stop()
	started := time.Now()
	for {
		children, err := directChildren(ownerPID, excludedPIDs)
		if err != nil {
			return err
		}
		if len(children) == 0 {
			return nil
		}
		childGrace := remainingGrace(started, grace)
		for _, child := range children {
			if child.Session <= 0 || child.Identity == "" {
				return errors.New("adopted child identity is unknown")
			}
			if child.isLive() {
				if child.Session == ownerSession && ownerPID != child.Session {
					return errors.New("adopted child shares an unowned process session")
				}
				if err := convergeSessionExcept(ctx, child.Session, childGrace, ownerPID); err != nil {
					return err
				}
			}
			var status unix.WaitStatus
			if _, err := unix.Wait4(child.PID, &status, unix.WNOHANG, nil); err != nil && !errors.Is(err, unix.ECHILD) && !errors.Is(err, unix.EINTR) {
				return fmt.Errorf("cannot reap adopted process: %w", err)
			}
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-deadline.C:
			return errors.New("adopted processes did not converge within their deadline")
		case <-time.After(scopePollInterval):
		}
	}
}

func fieldsAfterComm(stat string) []string {
	end := strings.LastIndex(stat, ")")
	if end < 0 || end+1 >= len(stat) {
		return nil
	}
	return strings.Fields(stat[end+1:])
}

func enableChildSubreaper() error { return unix.Prctl(unix.PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) }

// linuxOwnedScope attributes processes on Linux to one supervised scope by combining:
//  1. the scope's own session (and any detached sessions proven owned by this scope),
//  2. previously observed (PID, starttime) identities in the scope's process tree,
//  3. the per-scope random ownership token inherited via /proc/<pid>/environ for
//     detached descendants adopted by the subreaper daemon after helper death, and
//  4. transitive parent->child expansion from any live owned member.
//
// It never treats arbitrary daemon children or the daemon's own session as owned.
type ownedSession struct {
	// leaderIdentity is the starttime identity of the session leader (PID == SID).
	// Empty means the leader was already gone when the session was first observed,
	// so any later process with PID == SID proves the SID was recycled.
	leaderIdentity string
}

type linuxOwnedScope struct {
	helperPID        int
	sid              int
	helperIdentity   string
	scopeToken       string
	known            map[int]string
	ownedSessions    map[int]ownedSession
	nonMatching      map[int]string
	sidObservedEmpty bool
}

type linuxOwnedScopeAPI struct {
	ownerPID    func() int
	ownerSID    func(int) (int, error)
	snapshot    func() ([]sessionMember, error)
	readEnviron func(int) ([]byte, error)
	kill        func(int, syscall.Signal) error
	wait4       func(int, *unix.WaitStatus, int, *unix.Rusage) (int, error)
	now         func() time.Time
	wait        func(context.Context, time.Duration) error
}

func nativeLinuxOwnedScopeAPI() linuxOwnedScopeAPI {
	return linuxOwnedScopeAPI{
		ownerPID:    os.Getpid,
		ownerSID:    unix.Getsid,
		snapshot:    linuxProcessMembers,
		readEnviron: readProcEnviron,
		kill:        syscall.Kill,
		wait4:       unix.Wait4,
		now:         time.Now,
		wait: func(ctx context.Context, interval time.Duration) error {
			timer := time.NewTimer(interval)
			defer timer.Stop()
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-timer.C:
				return nil
			}
		},
	}
}

func newLinuxOwnedScope(helperPID, sid int, helperIdentity, scopeToken string) *linuxOwnedScope {
	return &linuxOwnedScope{
		helperPID:      helperPID,
		sid:            sid,
		helperIdentity: helperIdentity,
		scopeToken:     scopeToken,
		known:          make(map[int]string),
		ownedSessions:  make(map[int]ownedSession),
		nonMatching:    make(map[int]string),
	}
}

func readProcEnviron(pid int) ([]byte, error) {
	return os.ReadFile(filepath.Join("/proc", strconv.Itoa(pid), "environ"))
}

func hasScopeToken(pid int, token string, readEnviron func(int) ([]byte, error)) (bool, error) {
	if token == "" {
		return false, nil
	}
	data, err := readEnviron(pid)
	if errors.Is(err, os.ErrNotExist) || errors.Is(err, unix.ESRCH) ||
		errors.Is(err, os.ErrPermission) || errors.Is(err, unix.EACCES) || errors.Is(err, unix.EPERM) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("cannot inspect process scope environment %d: %w", pid, err)
	}
	want := []byte(ProcessScopeEnvVar + "=" + token)
	for len(data) > 0 {
		var entry []byte
		if sep := bytes.IndexByte(data, 0); sep >= 0 {
			entry, data = data[:sep], data[sep+1:]
		} else {
			entry, data = data, nil
		}
		if bytes.Equal(entry, want) {
			return true, nil
		}
	}
	return false, nil
}

func (s *linuxOwnedScope) discover(ownerPID, ownerSession int, all []sessionMember, readEnviron func(int) ([]byte, error)) ([]sessionMember, error) {
	if s.known == nil {
		s.known = make(map[int]string)
	}
	if s.ownedSessions == nil {
		s.ownedSessions = make(map[int]ownedSession)
	}
	if s.nonMatching == nil {
		s.nonMatching = make(map[int]string)
	}

	byPID := make(map[int]sessionMember, len(all))
	children := make(map[int][]sessionMember)
	bySession := make(map[int][]sessionMember)
	for _, member := range all {
		if member.PID <= 0 {
			return nil, errors.New("process scope snapshot contains an invalid PID")
		}
		if _, exists := byPID[member.PID]; exists {
			return nil, errors.New("process scope snapshot contains a duplicate PID")
		}
		byPID[member.PID] = member
		children[member.Parent] = append(children[member.Parent], member)
		if member.Session > 0 {
			bySession[member.Session] = append(bySession[member.Session], member)
		}
	}

	if s.sid > 0 && s.sid != ownerSession && !s.sidObservedEmpty {
		if _, exists := s.ownedSessions[s.sid]; !exists {
			leaderID := s.helperIdentity
			if leaderID == "" {
				if leader, ok := byPID[s.sid]; ok && leader.Session == s.sid {
					leaderID = leader.Identity
				}
			}
			s.ownedSessions[s.sid] = ownedSession{leaderIdentity: leaderID}
		}
	}

	// Fence every owned session against PID/SID recycling before matching members.
	for sid, owned := range s.ownedSessions {
		if leader, exists := byPID[sid]; exists {
			if owned.leaderIdentity == "" || leader.Identity != owned.leaderIdentity {
				delete(s.ownedSessions, sid)
				if sid == s.sid {
					s.sidObservedEmpty = true
				}
			}
		}
	}

	queue := make([]sessionMember, 0, len(s.known)+1)
	for _, member := range all {
		if member.PID == ownerPID {
			continue
		}
		if member.Session > 0 {
			if _, ok := s.ownedSessions[member.Session]; ok {
				queue = append(queue, member)
				continue
			}
		}
		if member.Identity != "" && s.known[member.PID] == member.Identity {
			queue = append(queue, member)
			continue
		}
		if s.scopeToken != "" && member.Parent == ownerPID && member.PID != s.helperPID && member.isLive() {
			if member.Identity != "" && s.nonMatching[member.PID] == member.Identity {
				continue
			}
			matched, err := hasScopeToken(member.PID, s.scopeToken, readEnviron)
			if err != nil {
				return nil, err
			}
			if matched {
				queue = append(queue, member)
			} else if member.Identity != "" {
				s.nonMatching[member.PID] = member.Identity
			}
		}
	}

	seen := make(map[int]sessionMember, len(queue))
	for i := 0; i < len(queue); i++ {
		member := queue[i]
		if member.PID == ownerPID {
			continue
		}
		if member.Identity == "" {
			return nil, errors.New("process scope member identity is unknown")
		}
		if _, exists := seen[member.PID]; exists {
			continue
		}
		seen[member.PID] = member
		s.known[member.PID] = member.Identity
		delete(s.nonMatching, member.PID)
		if member.Session > 0 && member.Session != ownerSession {
			if _, existed := s.ownedSessions[member.Session]; !existed {
				leaderID := ""
				if leader, ok := byPID[member.Session]; ok && leader.Session == member.Session {
					leaderID = leader.Identity
				}
				s.ownedSessions[member.Session] = ownedSession{leaderIdentity: leaderID}
				queue = append(queue, bySession[member.Session]...)
			}
		}
		if member.isLive() {
			queue = append(queue, children[member.PID]...)
		}
	}

	presentSessions := make(map[int]struct{}, len(s.ownedSessions))
	for _, member := range seen {
		if member.Session > 0 {
			presentSessions[member.Session] = struct{}{}
		}
	}
	for sid := range s.ownedSessions {
		if _, ok := presentSessions[sid]; !ok {
			delete(s.ownedSessions, sid)
			if sid == s.sid {
				s.sidObservedEmpty = true
			}
		}
	}
	for pid, id := range s.known {
		if member, ok := byPID[pid]; !ok || member.Identity != id {
			delete(s.known, pid)
		}
	}
	for pid, id := range s.nonMatching {
		if member, ok := byPID[pid]; !ok || member.Identity != id {
			delete(s.nonMatching, pid)
		}
	}

	owned := make([]sessionMember, 0, len(seen))
	for _, member := range seen {
		owned = append(owned, member)
	}
	sort.Slice(owned, func(i, j int) bool { return owned[i].PID < owned[j].PID })
	return owned, nil
}

func (s *linuxOwnedScope) converge(ctx context.Context, grace time.Duration, excludePID int, api linuxOwnedScopeAPI) error {
	ownerPID := api.ownerPID()
	ownerSession, err := api.ownerSID(ownerPID)
	if err != nil {
		return fmt.Errorf("cannot inspect process scope owner session: %w", err)
	}
	started := api.now()
	deadline := started.Add(scopeConvergenceBudget(grace))
	finalCheck := false
	for {
		all, err := api.snapshot()
		if err != nil {
			return err
		}
		owned, err := s.discover(ownerPID, ownerSession, all, api.readEnviron)
		if err != nil {
			return err
		}
		hasUnreapedZombie := false
		for _, member := range owned {
			if member.Parent != ownerPID || member.PID == s.helperPID || member.isLive() {
				continue
			}
			var status unix.WaitStatus
			waited, waitErr := api.wait4(member.PID, &status, unix.WNOHANG, nil)
			if waitErr != nil && !errors.Is(waitErr, unix.ECHILD) && !errors.Is(waitErr, unix.EINTR) {
				return fmt.Errorf("cannot reap adopted process: %w", waitErr)
			}
			if waited == 0 || errors.Is(waitErr, unix.EINTR) {
				hasUnreapedZombie = true
			}
		}
		active := selectScopeMembers(owned, excludePID)
		if len(active) == 0 && !hasUnreapedZombie {
			return nil
		}
		if finalCheck {
			return errors.New("process scope did not converge within its deadline")
		}
		if len(active) > 0 {
			active, err = parentsBeforeChildren(active)
			if err != nil {
				return err
			}
			sig := syscall.SIGTERM
			if api.now().Sub(started) >= grace {
				sig = syscall.SIGKILL
			}
			if err := s.signalMembers(ownerPID, ownerSession, active, sig, api); err != nil {
				return err
			}
		}
		remaining := deadline.Sub(api.now())
		if remaining <= 0 {
			return errors.New("process scope did not converge within its deadline")
		}
		interval, deadlineWait := scopeConvergenceInterval(remaining)
		if err := api.wait(ctx, interval); err != nil {
			return err
		}
		finalCheck = deadlineWait
	}
}

func (s *linuxOwnedScope) signalMembers(ownerPID, ownerSession int, active []sessionMember, sig syscall.Signal, api linuxOwnedScopeAPI) error {
	for _, member := range active {
		if member.Identity == "" {
			return errors.New("process scope member identity is unknown")
		}
		currentAll, err := api.snapshot()
		if err != nil {
			return err
		}
		currentOwned, err := s.discover(ownerPID, ownerSession, currentAll, api.readEnviron)
		if err != nil {
			return err
		}
		verified := false
		for _, item := range currentOwned {
			if item.PID == member.PID && item.Identity == member.Identity && item.isLive() {
				verified = true
				break
			}
		}
		if !verified {
			continue
		}
		if err := api.kill(member.PID, sig); err != nil && !errors.Is(err, syscall.ESRCH) {
			return fmt.Errorf("cannot signal process scope member: %w", err)
		}
	}
	return nil
}

func (p *posixProcess) ensureOwnedScope() *linuxOwnedScope {
	if p.ownedScope == nil {
		p.ownedScope = newLinuxOwnedScope(p.pid, p.sid, p.helperIdentity, p.scopeToken)
	}
	return p.ownedScope
}

func (p *posixProcess) convergeLinuxScope(ctx context.Context, grace time.Duration) error {
	scope := p.ensureOwnedScope()
	api := nativeLinuxOwnedScopeAPI()
	if err := scope.converge(ctx, grace, p.pid, api); err != nil {
		return err
	}
	p.streamErr = errors.Join(p.streamErr, p.closeOwnerStream())
	select {
	case <-p.done:
		return nil
	default:
	}
	helperTimer := time.NewTimer(helperGracePeriod)
	defer helperTimer.Stop()
	select {
	case <-p.done:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	case <-helperTimer.C:
		// Helper did not exit after its descendants converged (for example, SIGSTOPped);
		// force-converge the helper itself.
		return scope.converge(ctx, 0, 0, api)
	}
}

func (p *posixProcess) convergeOwnedAdoptedChildren(ctx context.Context, grace time.Duration) error {
	if p.scopeToken == "" {
		return nil
	}
	return p.ensureOwnedScope().converge(ctx, grace, 0, nativeLinuxOwnedScopeAPI())
}
