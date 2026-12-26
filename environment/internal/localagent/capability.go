package localagent

import (
	"context"
	"log/slog"
	"slices"
	"sync"
	"time"

	p "github.com/fengwk/kk-studio/environment/internal/protocol"
)

const (
	runtimeProbeTimeout     = 3 * time.Second
	runtimeProbeConcurrency = 4
)

func runtimeName(name string) bool {
	return slices.Contains(runtimeIDs, name)
}

func launchArgsUnsupported(runtime string, args []string) bool {
	return len(args) > 0 && slices.Contains(noLaunchArgsRuntimes, runtime)
}

func appendSystemPromptUnsupported(runtime, prompt string) bool {
	return prompt != "" && slices.Contains(noSkillRuntimes, runtime)
}

func runtimeCapability(name string, value ProbeResult) *p.LocalRuntimeCapability {
	runtime := value.Runtime
	if runtime == "" {
		runtime = name
	}
	return &p.LocalRuntimeCapability{PermissionMode: value.Capabilities.PermissionMode, Runtime: runtime, Version: value.Version, Installed: value.Installed, Supported: value.Supported, NativeAgent: value.Capabilities.NativeAgent, Answer: value.Capabilities.Answer, Compact: value.Capabilities.Compact, Steer: value.Capabilities.Steer}
}

func (s *Service) listModels(ctx context.Context, query *p.LocalModelQuery, out *p.LocalTurnResult) *p.LocalTurnResult {
	if s.host == nil {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	models, err := s.host.ListModels(ctx, query.GetRuntime(), query.GetCwd())
	if err != nil {
		out.ErrorCode = "MODEL_LIST_FAILED"
		return out
	}
	out.Models = models
	return out
}

func (s *Service) probe(ctx context.Context, probe *p.LocalRuntimeProbe, out *p.LocalTurnResult) *p.LocalTurnResult {
	if s.host == nil {
		out.ErrorCode = "UNAVAILABLE"
		return out
	}
	names := probe.Runtimes
	if len(names) == 0 {
		names = runtimeIDs
	}
	if len(names) > len(runtimeIDs) {
		out.ErrorCode = "INVALID_RUNTIME"
		return out
	}
	seen := make(map[string]bool, len(names))
	for _, name := range names {
		if !runtimeName(name) || seen[name] {
			out.ErrorCode = "INVALID_RUNTIME"
			return out
		}
		seen[name] = true
	}
	capabilities := make([]*p.LocalRuntimeCapability, len(names))
	jobs := make(chan int)
	var workers sync.WaitGroup
	for range min(runtimeProbeConcurrency, len(names)) {
		workers.Add(1)
		go func() {
			defer workers.Done()
			for index := range jobs {
				func() {
					defer func() {
						if recovered := recover(); recovered != nil {
							slog.Error("Local runtime probe panicked", "runtime", names[index], "panic", recovered)
							capabilities[index] = &p.LocalRuntimeCapability{Runtime: names[index], ProbeFailed: true}
						}
					}()
					probeCtx, cancel := context.WithTimeout(ctx, runtimeProbeTimeout)
					value, err := s.host.Probe(probeCtx, names[index])
					cancel()
					if err != nil {
						// One broken runtime must not discard the other probe results.
						capabilities[index] = &p.LocalRuntimeCapability{Runtime: names[index], ProbeFailed: true}
						return
					}
					capabilities[index] = runtimeCapability(names[index], value)
				}()
			}
		}()
	}
	for index := range names {
		jobs <- index
	}
	close(jobs)
	workers.Wait()
	out.Capabilities = append(out.Capabilities, capabilities...)
	return out
}
