package skillstore

import (
	"encoding/json/v2"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/fengwk/kk-studio/environment/internal/id"
	"github.com/fengwk/kk-studio/environment/internal/skillset"
)

type Item struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Path        string `json:"path,omitempty"`
}

type Package struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Skills      []Item `json:"skills"`
}

func readManifest(root *os.Root, dir, name string) (Package, error) {
	body, _, err := skillset.ReadFile(root, filepath.Join(dir, manifestName), maxUnpackedBytes, false)
	if err != nil {
		return Package{}, err
	}
	var p Package
	if err := json.Unmarshal(body, &p, json.RejectUnknownMembers(true)); err != nil || strings.TrimSpace(p.Description) == "" || len(p.Skills) == 0 || len(p.Skills) > maxSkills {
		return Package{}, coded(CodeInvalidPackage, "invalid skill manifest")
	}
	if p.Name != name {
		return Package{}, coded(CodeNameMismatch, "package name differs from manifest")
	}
	seen := map[string]bool{}
	for i, item := range p.Skills {
		relative := "skills/" + strconv.Itoa(i)
		if item.Path != relative+"/SKILL.md" || seen[item.Name] {
			return Package{}, coded(CodeInvalidPackage, "invalid or duplicate skill entry")
		}
		seen[item.Name] = true
		file, err := skillset.ReadSkill(root, filepath.Join(dir, filepath.FromSlash(relative)))
		if err != nil {
			return Package{}, &codedError{CodeInvalidSkill, err}
		}
		if file.Name != item.Name {
			return Package{}, coded(CodeNameMismatch, "skill name differs from manifest")
		}
		if file.Description != item.Description {
			return Package{}, coded(CodeInvalidSkill, "skill description differs from manifest")
		}
		p.Skills[i].Path = file.Location
	}
	return p, nil
}

// List returns package summaries, or the skills of one named package.
func (s *Store) List(name string) ([]Item, error) {
	if name == "builtin" {
		return []Item{s.builtin}, nil
	}
	s.swap.RLock()
	defer s.swap.RUnlock()
	root, entries, err := s.list()
	if err != nil {
		return nil, err
	}
	if root != nil {
		defer root.Close()
	}
	summaries := []Item{{Name: "builtin", Description: "Built-in KK Studio tools"}}
	var selected []Item
	seen := map[string]bool{}
	for _, entry := range entries {
		key, err := id.Parse(entry.Name())
		if err != nil {
			continue
		}
		_, p, err := read(root, key)
		if err != nil {
			return nil, err
		}
		if seen[p.Name] {
			return nil, errors.New("duplicate installed package name")
		}
		seen[p.Name] = true
		summaries = append(summaries, Item{Name: p.Name, Description: p.Description})
		if name == p.Name {
			selected = p.Skills
		}
	}
	if name == "" {
		return summaries, nil
	}
	if selected == nil {
		return nil, ErrUnknownPackage
	}
	return selected, nil
}

var ErrUnknownPackage = errors.New("skill package not found")
