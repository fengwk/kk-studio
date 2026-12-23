package runtime

func (g *OutboundGate) BoundEnvironment() (string, bool) {
	g.mu.RLock()
	defer g.mu.RUnlock()
	return g.environmentID, g.environmentID != ""
}

func (r *EnvironmentConfigRuntime) HasAppliedConfiguration() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.initialized
}
