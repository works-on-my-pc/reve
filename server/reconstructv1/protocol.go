// Package v1 is the transport contract for a private, outbound reconstruction worker.
package v1

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"slices"
	"strings"
)

type Photo struct{ ID, SHA string }
type Job struct {
	ID       string
	Revision int
	Lease    string
	Photos   []Photo
}
type Report struct {
	ID                    string
	Revision              int
	Stage                 int
	Run                   string
	Sources               []string
	Checkpoints           []string
	Findings, Suggestions []string
	State                 string
	Model                 []byte
}

func Digest(data []byte) string { return fmt.Sprintf("%x", sha256.Sum256(data)) }

func validDigest(h string) bool {
	if len(h) != sha256.Size*2 || strings.ToLower(h) != h {
		return false
	}
	_, err := hex.DecodeString(h)
	return err == nil
}

func validateCheckpoints(checkpoints []string) error {
	if len(checkpoints) != 21 {
		return fmt.Errorf("incomplete walkthrough")
	}
	for i, h := range checkpoints {
		if !validDigest(h) || slices.Contains(checkpoints[:i], h) {
			return fmt.Errorf("invalid checkpoint %d", i+1)
		}
	}
	return nil
}

// Validate binds the worker's attestation to the ordered evidence. The worker
// independently verifies and replays the sealed chain before reporting success.
func (r Report) Validate(job Job) error {
	if r.ID != job.ID || r.Revision != job.Revision || len(job.Photos) == 0 || len(r.Sources) != len(job.Photos) || r.Stage < 0 || r.Stage > 21 {
		return fmt.Errorf("wrong revision or stage")
	}
	for i, p := range job.Photos {
		if r.Sources[i] != p.SHA {
			return fmt.Errorf("wrong source at %d", i)
		}
	}
	if len(r.Model) > 0 {
		if r.Stage < 15 {
			return fmt.Errorf("draft needs the geometry checkpoint")
		}
		var doc struct {
			Asset   struct{ Version string }
			Buffers []struct{ URI string }
			Images  []json.RawMessage
			Meshes  []json.RawMessage
		}
		if json.Unmarshal(r.Model, &doc) != nil || doc.Asset.Version != "2.0" || len(doc.Meshes) == 0 || len(doc.Buffers) != 1 || len(doc.Images) != 0 || !strings.HasPrefix(doc.Buffers[0].URI, "data:application/octet-stream;base64,") {
			return fmt.Errorf("expected self-contained glTF")
		}
	}
	switch r.State {
	case "processing":
		return nil
	case "more_evidence_required", "correction_required":
		if len(r.Findings) == 0 {
			return fmt.Errorf("include a finding")
		}
		return nil
	case "verified":
		if r.Stage != 21 || r.Run == "" || len(r.Findings) != 0 {
			return fmt.Errorf("incomplete review")
		}
		if len(r.Model) == 0 {
			return fmt.Errorf("missing verified model")
		}
		return validateCheckpoints(r.Checkpoints)
	}
	return fmt.Errorf("unknown worker state")
}

// ReleaseJob carries human decisions, bound to the accepted model and every
// checkpoint. Release verification is distinct from serving a public model.
type ReleaseJob struct {
	ID                   string
	Revision             int
	Run, Lease, ModelSHA string
	Checkpoints          []string
	Approvals            []Approval
}

type Approval struct {
	Target, DecisionID, Actor string
}

type ReleaseReceipt struct {
	ID                                     string
	Revision                               int
	Run, ModelSHA, Parent                  string
	State, ReleaseRun, Checkpoint, Finding string
}

func (j ReleaseJob) Validate() error {
	if j.ID == "" || j.Revision < 1 || j.Run == "" || !validDigest(j.ModelSHA) || len(j.Approvals) != 3 {
		return fmt.Errorf("incomplete release evidence")
	}
	targets := map[string]bool{"plan": true, "cutaway": true, "walkthrough": true}
	seen := map[string]bool{}
	for _, approval := range j.Approvals {
		if !targets[approval.Target] || approval.DecisionID == "" || seen[approval.DecisionID] || approval.Actor == "" {
			return fmt.Errorf("missing or duplicate release decision")
		}
		delete(targets, approval.Target)
		seen[approval.DecisionID] = true
	}
	return validateCheckpoints(j.Checkpoints)
}

func (j ReleaseJob) Receipt() ReleaseReceipt {
	if len(j.Checkpoints) != 21 {
		return ReleaseReceipt{}
	}
	return ReleaseReceipt{ID: j.ID, Revision: j.Revision, Run: j.Run, ModelSHA: j.ModelSHA, Parent: j.Checkpoints[20], State: "processing"}
}

func (r ReleaseReceipt) Validate(j ReleaseJob) error {
	if e := j.Validate(); e != nil {
		return e
	}
	if r.ID != j.ID || r.Revision != j.Revision || r.Run != j.Run || r.ModelSHA != j.ModelSHA || r.Parent != j.Checkpoints[20] {
		return fmt.Errorf("release candidate changed")
	}
	switch r.State {
	case "processing":
		if r.ReleaseRun == "" && r.Checkpoint == "" && r.Finding == "" {
			return nil
		}
	case "blocked":
		if r.Finding != "" && r.Checkpoint == "" && r.ReleaseRun == "" {
			return nil
		}
	case "verified":
		if validDigest(r.Checkpoint) && !slices.Contains(j.Checkpoints, r.Checkpoint) && r.ReleaseRun != "" && r.ReleaseRun != j.Run && r.Finding == "" {
			return nil
		}
	}
	return fmt.Errorf("invalid release receipt")
}
