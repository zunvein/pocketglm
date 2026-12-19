package zbridge

import "testing"

func idsOf(models []ModelInfo) map[string]ModelInfo {
    out := make(map[string]ModelInfo, len(models))
    for _, m := range models {
        out[m.ID] = m
    }
    return out
}

func TestSupplementModelsAddsRetiredIDs(t *testing.T) {
    got := supplementModels([]ModelInfo{{ID: "glm-5.4"}, {ID: "glm-5.3"}, {ID: "glm-5.3-flash"}})
    byID := idsOf(got)
    for _, want := range []string{"glm-5.4", "glm-5.3", "glm-5.3-flash", "glm-5.2", "glm-4.7", "glm-4.6v"} {
        if _, ok := byID[want]; !ok {
            t.Fatalf("missing %s in %v", want, got)
        }
    }
    if len(got) != 6 {
        t.Fatalf("want 6 models, got %d", len(got))
    }
}

func TestSupplementModelsKeepsUpstreamEntry(t *testing.T) {
    got := supplementModels([]ModelInfo{{ID: "glm-5.2", Name: "upstream name"}})
    n := 0
    for _, m := range got {
        if m.ID != "glm-5.2" {
            continue
        }
        n++
        if m.Name != "upstream name" {
            t.Fatalf("upstream entry overridden: %+v", m)
        }
    }
    if n != 1 {
        t.Fatalf("glm-5.2 appears %d times", n)
    }
}
