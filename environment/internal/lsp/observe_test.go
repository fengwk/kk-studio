package lsp

func (p *Pool) ActiveClientCount() int { p.mu.Lock(); defer p.mu.Unlock(); return len(p.entries) }
