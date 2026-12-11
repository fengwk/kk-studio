package protocol

import "strings"

func validateCapabilityConfig(c *CapabilityConfig) error {
	if c.Version < 0 {
		return invalid("capabilityConfig.version must be non-negative")
	}
	if strings.TrimSpace(c.Capability) == "" || strings.TrimSpace(c.Capability) != c.Capability ||
		utf16Length(c.Capability) > 256 || !serverIDPattern.MatchString(c.Capability) {
		return invalid("capabilityConfig.capability has invalid syntax")
	}
	return nil
}

func validateCapabilityConfigResult(result *CapabilityConfigResult) error {
	if result.Version < 0 {
		return invalid("capabilityConfigResult.version must be non-negative")
	}
	if strings.TrimSpace(result.Capability) == "" || strings.TrimSpace(result.Capability) != result.Capability ||
		utf16Length(result.Capability) > 256 || !serverIDPattern.MatchString(result.Capability) {
		return invalid("capabilityConfigResult.capability has invalid syntax")
	}
	if result.Code == "" {
		if result.Field != "" {
			return invalid("capabilityConfigResult.field requires a failure code")
		}
		return nil
	}
	if !ideCodePattern.MatchString(result.Code) {
		return invalid("capabilityConfigResult.code has invalid syntax")
	}
	if result.Field != "" && (utf16Length(result.Field) > 256 || !fieldPathPattern.MatchString(result.Field)) {
		return invalid("capabilityConfigResult.field has invalid syntax")
	}
	return nil
}
