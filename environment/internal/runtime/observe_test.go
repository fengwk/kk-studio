package runtime

func (r *EnvironmentConfigRuntime) HasAppliedConfiguration() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.initialized
}
